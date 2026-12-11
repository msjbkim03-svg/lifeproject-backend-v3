package com.example.demo.chat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;

// 마을 접속자 보관소 (Redis)
// 예전에는 서버 메모리(ConcurrentHashMap)에 있어서 서버가 2대면 명단이 둘로 나뉘었음
// → 지금은 모든 서버가 같은 Redis 를 봄
//
// Redis 키
//   chat:s:{접속id}     HASH  접속자 한 명 (회원번호·닉네임·나이·성별·장소·x·방향·걷기·번호표·코스튬·나라·clientId·서버id)
//   chat:c:{나라}       SET   그 나라 마을에 있는 접속id 모음
//   chat:m:{회원번호}   SET   그 회원의 접속id 모음 (탭 여러 개 → 마지막 탭만 남기기)
//   chat:k:{clientId}   SET   브라우저 창 하나의 접속id (창 닫을 때 beacon 으로 빼기)
//   chat:seq            번호표 발급기 (INCR → 서버가 여러 대여도 번호가 안 겹침)
//   chat:cd:{회원번호}  3초 도배 제한 (SET NX PX 3000 → 3초 안에 두 번째는 실패)
//   chat:listen:{해시}  구독 확인 결과 5초 기억
//   chat:node:{서버id}  이 서버가 살아 있다는 표시 (10초마다 다시 씀, 30초 지나면 사라짐)
//                       → 서버가 갑자기 꺼지면 그 서버 접속자는 명단을 읽을 때 정리됨
//
// 접속id = 서버id + ":" + 웹소켓 세션id (서버마다 세션id 가 겹칠 일을 없앰)
@Component
public class ChatPresenceStore {

	private static final Logger log = LoggerFactory.getLogger(ChatPresenceStore.class);

	static final String S = "chat:s:";
	static final String C = "chat:c:";
	static final String M = "chat:m:";
	static final String K = "chat:k:";
	static final String SEQ = "chat:seq";
	static final String CD = "chat:cd:";
	static final String LISTEN = "chat:listen:";
	static final String NODE = "chat:node:";
	private static final long NODE_TTL_MS = 30_000L;
	private static final long HEARTBEAT_MS = 10_000L;
	private static final int MAX_COSTUME = 8;

	// 있을 때만 통째로 다시 씀 ('u') / 새로 만듦 ('c')
	// → 다른 서버가 방금 지운 접속자를 늦게 온 move 가 되살리지 않게 (확인+쓰기를 한 번에)
	private static final DefaultRedisScript<Long> SAVE = new DefaultRedisScript<>(
			"if ARGV[1] == 'u' and redis.call('EXISTS', KEYS[1]) == 0 then return 0 end "
			+ "redis.call('DEL', KEYS[1]) "
			+ "for i = 2, #ARGV, 2 do redis.call('HSET', KEYS[1], ARGV[i], ARGV[i + 1]) end "
			+ "return 1",
			Long.class);

	private final StringRedisTemplate redis;
	private final String nodeId;
	private final ScheduledExecutorService heartbeat;

	@Autowired
	public ChatPresenceStore(StringRedisTemplate redis) {
		this(redis, UUID.randomUUID().toString().substring(0, 8), true);
	}

	// 테스트에서 서버 두 대를 흉내 낼 때 씀
	ChatPresenceStore(StringRedisTemplate redis, String nodeId, boolean startHeartbeat) {
		this.redis = redis;
		this.nodeId = nodeId;
		if (startHeartbeat) {
			this.heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
				Thread t = new Thread(r, "chat-node-heartbeat");
				t.setDaemon(true);
				return t;
			});
			beat(); // 시작하자마자 한 번 (명단을 읽을 때 이 서버가 바로 살아 있는 것으로 보이게)
			this.heartbeat.scheduleAtFixedRate(this::beat, HEARTBEAT_MS, HEARTBEAT_MS, TimeUnit.MILLISECONDS);
		} else {
			this.heartbeat = null;
			beat();
		}
	}

	public String nodeId() {
		return nodeId;
	}

	public String gid(String sessionId) {
		return nodeId + ":" + sessionId;
	}

	void beat() {
		try {
			redis.opsForValue().set(NODE + nodeId, "1", NODE_TTL_MS, TimeUnit.MILLISECONDS);
		} catch (RuntimeException e) {
			log.warn("채팅 서버 표시(heartbeat) 실패: {}", e.getMessage());
		}
	}

	@PreDestroy
	public void shutdown() {
		if (heartbeat != null) heartbeat.shutdownNow();
		try {
			redis.delete(NODE + nodeId);
		} catch (RuntimeException e) {
			// 끄는 중이면 무시
		}
	}

	// ---------- 접속자 한 명 ----------

	public ChatPlayerDTO load(String gid) {
		Map<Object, Object> h = redis.opsForHash().entries(S + gid);
		return h == null || h.isEmpty() ? null : fromHash(h);
	}

	// 새로 저장 (나라·회원·창이 바뀌었으면 모음(SET)도 같이 옮김)
	public void create(String gid, ChatPlayerDTO p, ChatPlayerDTO old) {
		redis.execute(SAVE, List.of(S + gid), args('c', p));
		if (old != null && old.getCountryCode() != null && !old.getCountryCode().equals(p.getCountryCode())) {
			redis.opsForSet().remove(C + old.getCountryCode(), gid);
		}
		if (old != null && old.getMemberId() > 0 && old.getMemberId() != p.getMemberId()) {
			redis.opsForSet().remove(M + old.getMemberId(), gid);
		}
		if (old != null && old.getClientId() != null && !old.getClientId().equals(p.getClientId())) {
			redis.opsForSet().remove(K + old.getClientId(), gid);
		}
		index(gid, p);
	}

	// 있을 때만 고쳐 씀 (없으면 false = 그사이 다른 곳에서 빠짐)
	public boolean update(String gid, ChatPlayerDTO p) {
		Long ok = redis.execute(SAVE, List.of(S + gid), args('u', p));
		if (ok == null || ok == 0) return false;
		index(gid, p);
		return true;
	}

	private void index(String gid, ChatPlayerDTO p) {
		redis.opsForSet().add(C + p.getCountryCode(), gid);
		if (p.getMemberId() > 0) redis.opsForSet().add(M + p.getMemberId(), gid);
		if (p.getClientId() != null && !p.getClientId().isEmpty()) redis.opsForSet().add(K + p.getClientId(), gid);
	}

	// 지우고 원래 있던 사람을 돌려줌 (없었으면 null)
	public ChatPlayerDTO remove(String gid) {
		ChatPlayerDTO p = load(gid);
		redis.delete(S + gid);
		if (p != null) unindex(gid, p);
		return p;
	}

	private void unindex(String gid, ChatPlayerDTO p) {
		if (p.getCountryCode() != null) redis.opsForSet().remove(C + p.getCountryCode(), gid);
		if (p.getMemberId() > 0) redis.opsForSet().remove(M + p.getMemberId(), gid);
		if (p.getClientId() != null && !p.getClientId().isEmpty()) redis.opsForSet().remove(K + p.getClientId(), gid);
	}

	// ---------- 여러 명 ----------

	// 그 나라 마을 사람들 (죽은 서버의 접속자 · 빈 기록은 여기서 정리)
	public Map<String, ChatPlayerDTO> inCountry(String countryCode) {
		Set<String> gids = redis.opsForSet().members(C + countryCode);
		Map<String, ChatPlayerDTO> loaded = loadAll(gids);
		Map<String, ChatPlayerDTO> result = new LinkedHashMap<>();
		for (Map.Entry<String, ChatPlayerDTO> e : loaded.entrySet()) {
			ChatPlayerDTO p = e.getValue();
			if (p == null) {
				redis.opsForSet().remove(C + countryCode, e.getKey());
			} else if (!countryCode.equals(p.getCountryCode())) {
				redis.opsForSet().remove(C + countryCode, e.getKey()); // 다른 나라로 옮겨 간 흔적
			} else {
				result.put(e.getKey(), p);
			}
		}
		removeDead(result);
		return result;
	}

	// 그 회원의 다른 접속(탭)들
	public Map<String, ChatPlayerDTO> ofMember(int memberId) {
		Map<String, ChatPlayerDTO> loaded = loadAll(redis.opsForSet().members(M + memberId));
		Map<String, ChatPlayerDTO> result = new LinkedHashMap<>();
		loaded.forEach((gid, p) -> {
			if (p != null && p.getMemberId() == memberId) result.put(gid, p);
			else redis.opsForSet().remove(M + memberId, gid);
		});
		return result;
	}

	// 브라우저 창 하나(clientId)의 접속들
	public Map<String, ChatPlayerDTO> ofClient(String clientId) {
		Map<String, ChatPlayerDTO> loaded = loadAll(redis.opsForSet().members(K + clientId));
		Map<String, ChatPlayerDTO> result = new LinkedHashMap<>();
		loaded.forEach((gid, p) -> {
			if (p != null && clientId.equals(p.getClientId())) result.put(gid, p);
			else redis.opsForSet().remove(K + clientId, gid);
		});
		return result;
	}

	private Map<String, ChatPlayerDTO> loadAll(Collection<String> gids) {
		Map<String, ChatPlayerDTO> out = new LinkedHashMap<>();
		if (gids == null || gids.isEmpty()) return out;
		List<String> list = new ArrayList<>(gids);
		// 한 번에 묶어서 요청 (사람 수만큼 왕복하지 않게)
		List<Object> hashes = redis.executePipelined((RedisCallback<Object>) conn -> {
			for (String gid : list) conn.hashCommands().hGetAll((S + gid).getBytes(StandardCharsets.UTF_8));
			return null;
		});
		for (int i = 0; i < list.size(); i++) {
			Object h = i < hashes.size() ? hashes.get(i) : null;
			out.put(list.get(i), h instanceof Map<?, ?> m && !m.isEmpty() ? fromHash(m) : null);
		}
		return out;
	}

	// 서버 표시가 사라진(꺼진) 서버의 접속자는 지움
	private void removeDead(Map<String, ChatPlayerDTO> players) {
		Map<String, Boolean> alive = new HashMap<>();
		alive.put(nodeId, true);
		players.entrySet().removeIf(e -> {
			String node = nodeOf(e.getKey());
			boolean ok = alive.computeIfAbsent(node, n -> Boolean.TRUE.equals(redis.hasKey(NODE + n)));
			if (!ok) {
				redis.delete(S + e.getKey());
				unindex(e.getKey(), e.getValue());
			}
			return !ok;
		});
	}

	static String nodeOf(String gid) {
		int i = gid.indexOf(':');
		return i < 0 ? gid : gid.substring(0, i);
	}

	// ---------- 번호표 · 3초 제한 · 구독 확인 기억 ----------

	public long nextSeq() {
		Long n = redis.opsForValue().increment(SEQ);
		return n == null ? System.nanoTime() : n;
	}

	// true = 지금 말해도 됨 (3초 안에 처음), false = 3초 안에 또 보냄
	public boolean tryCooldown(int memberId, long ms) {
		Boolean ok = redis.opsForValue().setIfAbsent(CD + memberId, "1", ms, TimeUnit.MILLISECONDS);
		return Boolean.TRUE.equals(ok);
	}

	public boolean listenCached(String cacheKey) {
		return Boolean.TRUE.equals(redis.hasKey(LISTEN + sha256(cacheKey)));
	}

	public void cacheListen(String cacheKey, long ms) {
		redis.opsForValue().set(LISTEN + sha256(cacheKey), "1", ms, TimeUnit.MILLISECONDS);
	}

	// ---------- 변환 ----------

	private String[] args(char mode, ChatPlayerDTO p) {
		List<String> a = new ArrayList<>();
		a.add(String.valueOf(mode));
		put(a, "mid", String.valueOf(p.getMemberId()));
		put(a, "nick", p.getNickname());
		put(a, "age", String.valueOf(p.getAge()));
		put(a, "gender", p.getGender());
		put(a, "place", p.getPlace());
		put(a, "x", String.valueOf(p.getX()));
		put(a, "dir", p.getDir());
		put(a, "walk", p.isWalking() ? "1" : "0");
		put(a, "seq", String.valueOf(p.getPlaceSeq()));
		put(a, "cc", p.getCountryCode());
		put(a, "cid", p.getClientId());
		put(a, "node", nodeId);
		if (p.getCostume() != null) {
			int n = 0;
			for (Map.Entry<String, String> e : p.getCostume().entrySet()) {
				if (n++ >= MAX_COSTUME) break;
				String k = e.getKey();
				if (k == null || k.length() > 20) continue;
				String v = e.getValue();
				put(a, "c." + k, v == null ? "\u0000" : (v.length() > 40 ? v.substring(0, 40) : v));
			}
			if (p.getCostume().isEmpty()) put(a, "c", "{}");
		}
		return a.toArray(String[]::new);
	}

	private static void put(List<String> a, String k, String v) {
		if (v == null) return;
		a.add(k);
		a.add(v);
	}

	private static ChatPlayerDTO fromHash(Map<?, ?> h) {
		ChatPlayerDTO p = new ChatPlayerDTO();
		p.setMemberId(intOf(h.get("mid")));
		p.setNickname(str(h.get("nick")));
		p.setAge(intOf(h.get("age")));
		p.setGender(str(h.get("gender")));
		p.setPlace(str(h.get("place")));
		p.setX(dblOf(h.get("x")));
		p.setDir(str(h.get("dir")));
		p.setWalking("1".equals(str(h.get("walk"))));
		p.setPlaceSeq(longOf(h.get("seq")));
		p.setCountryCode(str(h.get("cc")));
		p.setClientId(str(h.get("cid")));
		Map<String, String> costume = null;
		for (Map.Entry<?, ?> e : h.entrySet()) {
			String k = String.valueOf(e.getKey());
			if (k.startsWith("c.")) {
				if (costume == null) costume = new LinkedHashMap<>();
				String v = str(e.getValue());
				costume.put(k.substring(2), "\u0000".equals(v) ? null : v);
			} else if (k.equals("c") && costume == null) {
				costume = new LinkedHashMap<>();
			}
		}
		p.setCostume(costume);
		return p;
	}

	private static String str(Object o) {
		return o == null ? null : o.toString();
	}

	private static int intOf(Object o) {
		try {
			return o == null ? 0 : Integer.parseInt(o.toString());
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	private static long longOf(Object o) {
		try {
			return o == null ? 0 : Long.parseLong(o.toString());
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	private static double dblOf(Object o) {
		try {
			return o == null ? 0 : Double.parseDouble(o.toString());
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	static String sha256(String s) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			StringBuilder sb = new StringBuilder();
			for (byte b : md.digest(s.getBytes(StandardCharsets.UTF_8))) sb.append(String.format("%02x", b));
			return sb.toString();
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
