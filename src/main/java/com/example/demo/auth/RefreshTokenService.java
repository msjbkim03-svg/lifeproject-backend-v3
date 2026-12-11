package com.example.demo.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

// Refresh 토큰 보관소 (Redis)
// - 브라우저에는 아무 뜻 없는 긴 랜덤 문자열만 줌 (HttpOnly 쿠키 → 자바스크립트가 못 읽음)
// - Redis 에는 그 문자열의 SHA-256 값만 저장 (Redis 가 털려도 원래 토큰은 모름)
// - 한 번 쓰면 바로 지우고 새 토큰을 줌 (회전, rotation)
// - 이미 쓴 토큰이 다시 오면 = 누가 훔쳐서 쓴 것 → 그 회원의 Refresh 토큰을 전부 지움 (재사용 감지)
//
// Redis 키
//   auth:rt:{해시}       → "회원번호|비밀번호버전|최종만료(ms)"   (TTL = 최종만료까지)
//   auth:rt:used:{해시}  → "회원번호|회전한 시각(ms)"  (이미 회전된 토큰 표시, TTL = 원래 남은 시간)
//
// 탭 두 개가 같은 쿠키로 거의 동시에 새로 받으려 하면 한쪽은 "이미 쓴 토큰"이 됨
// → 회전한 지 10초 안이면 정상적인 겹침으로 보고 전부 지우지는 않음 (그 요청만 실패)
//   auth:rt:m:{회원번호} → 그 회원의 살아 있는 토큰 해시 모음 (전부 지우기용)
@Service
public class RefreshTokenService {

	private static final String KEY = "auth:rt:";
	private static final String USED = "auth:rt:used:";
	private static final String MEMBER = "auth:rt:m:";

	// 꺼내면서 지우기 (GETDEL 대신, Redis 버전 상관없이 동작)
	private static final DefaultRedisScript<String> GET_DEL = new DefaultRedisScript<>(
			"local v = redis.call('GET', KEYS[1]) if v then redis.call('DEL', KEYS[1]) end return v", String.class);

	// 키를 꺼내면서 동시에 지우기 (두 요청이 같은 토큰으로 동시에 와도 한쪽만 성공)
	// 없으면 "이미 쓴 토큰" 표시를 확인해서 재사용이면 REUSE:회원번호 를 돌려줌
	private static final DefaultRedisScript<String> TAKE = new DefaultRedisScript<>(
			"if redis.replicate_commands then redis.replicate_commands() end "
			+ "local v = redis.call('GET', KEYS[1]) "
			+ "if v then "
			+ "  local ttl = redis.call('PTTL', KEYS[1]) "
			+ "  redis.call('DEL', KEYS[1]) "
			+ "  local mid = string.match(v, '^([^|]+)') "
			+ "  local tm = redis.call('TIME') "
			+ "  local now = tonumber(tm[1]) * 1000 + math.floor(tonumber(tm[2]) / 1000) "
			+ "  if ttl and ttl > 0 then redis.call('SET', KEYS[2], mid .. '|' .. now, 'PX', ttl) end "
			+ "  return v "
			+ "end "
			+ "local u = redis.call('GET', KEYS[2]) "
			+ "if u then return 'REUSE:' .. u end "
			+ "return false",
			String.class);

	private final StringRedisTemplate redis;
	private final long refreshMs;
	private final long reuseGraceMs;
	private final SecureRandom random = new SecureRandom();

	@Autowired
	public RefreshTokenService(StringRedisTemplate redis,
			@Value("${jwt.refresh-expiration:1209600000}") long refreshMs) {
		this(redis, refreshMs, 10_000L);
	}

	RefreshTokenService(StringRedisTemplate redis, long refreshMs, long reuseGraceMs) {
		this.redis = redis;
		this.refreshMs = refreshMs;
		this.reuseGraceMs = reuseGraceMs;
	}

	// 새로 발급된 Refresh 토큰 (token 은 쿠키에만 넣고, expiresAt 은 화면의 "로그인 남은 시간" 용)
	public record Issued(String token, long expiresAt) {}

	// 확인된 Refresh 토큰 주인
	public record Owner(int memberId, String pv, long expiresAt) {}

	// 로그인할 때: 최종 만료 = 지금 + 14일
	public Issued issue(int memberId, String pv) {
		return issue(memberId, pv, System.currentTimeMillis() + refreshMs);
	}

	// 회전할 때: 최종 만료는 처음 로그인 때 값 그대로 (계속 연장되지 않음 → 14일 뒤엔 다시 로그인)
	public Issued issue(int memberId, String pv, long expiresAt) {
		long ttl = expiresAt - System.currentTimeMillis();
		if (ttl <= 0) throw new IllegalArgumentException("이미 만료된 시각이에요.");
		byte[] buf = new byte[32];
		random.nextBytes(buf);
		String token = Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
		String hash = hash(token);
		redis.opsForValue().set(KEY + hash, memberId + "|" + (pv == null ? "" : pv) + "|" + expiresAt, ttl,
				TimeUnit.MILLISECONDS);
		String mk = MEMBER + memberId;
		redis.opsForSet().add(mk, hash);
		Long left = redis.getExpire(mk, TimeUnit.MILLISECONDS);
		if (left == null || left < ttl) redis.expire(mk, ttl, TimeUnit.MILLISECONDS);
		return new Issued(token, expiresAt);
	}

	// 쿠키로 온 토큰을 꺼내서 지움 (한 번만 쓸 수 있음)
	// 없거나 만료면 null, 이미 쓴 토큰이면 그 회원의 토큰을 전부 지우고 null
	public Owner consume(String token) {
		if (token == null || token.isEmpty() || token.length() > 200) return null;
		String hash = hash(token);
		String v = redis.execute(TAKE, List.of(KEY + hash, USED + hash));
		if (v == null) return null;
		if (v.startsWith("REUSE:")) {
			String[] u = v.substring(6).split("\\|", -1);
			try {
				long rotatedAt = u.length > 1 ? Long.parseLong(u[1]) : 0L;
				if (System.currentTimeMillis() - rotatedAt > reuseGraceMs) {
					revokeAll(Integer.parseInt(u[0])); // 시간이 꽤 지난 옛 토큰 = 훔친 것으로 봄
				}
			} catch (NumberFormatException e) {
				// 형식이 깨진 값이면 무시
			}
			return null;
		}
		String[] p = v.split("\\|", -1);
		if (p.length != 3) return null;
		try {
			int memberId = Integer.parseInt(p[0]);
			redis.opsForSet().remove(MEMBER + memberId, hash);
			long exp = Long.parseLong(p[2]);
			if (exp <= System.currentTimeMillis()) return null;
			return new Owner(memberId, p[1].isEmpty() ? null : p[1], exp);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	// 로그아웃: 이 토큰 하나만 지움
	public void revoke(String token) {
		if (token == null || token.isEmpty() || token.length() > 200) return;
		String hash = hash(token);
		// GETDEL 은 Redis 6.2 이상만 있어서, 옛 버전에서도 되게 Lua 로 GET + DEL 을 한 번에 실행
		String v = redis.execute(GET_DEL, List.of(KEY + hash));
		if (v != null) {
			String mid = v.split("\\|", -1)[0];
			redis.opsForSet().remove(MEMBER + mid, hash);
		}
	}

	// 그 회원의 Refresh 토큰을 전부 지움 (재사용 감지 · 필요하면 비밀번호 변경·탈퇴에서도 사용 가능)
	public void revokeAll(int memberId) {
		String mk = MEMBER + memberId;
		Set<String> hashes = redis.opsForSet().members(mk);
		if (hashes != null && !hashes.isEmpty()) {
			redis.delete(hashes.stream().map(h -> KEY + h).toList());
		}
		redis.delete(mk);
	}

	public long refreshMs() {
		return refreshMs;
	}

	static String hash(String token) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(md.digest(token.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
