package com.example.demo.chat;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Service;

import com.auth0.jwt.interfaces.DecodedJWT;
import com.example.demo.commons.JwtUtil;
import com.example.demo.member.MemberDAO;
import com.example.demo.member.MemberDTO;

// 마을 채팅 (C15) · 같은 나라 접속자 (C14)
// v3: 접속자 명단 · 번호표 · 3초 제한 · 구독 확인 기억을 서버 메모리 → Redis(ChatPresenceStore)로 옮김
//     → 서버를 2대 이상 띄워도 모두 같은 명단 · 같은 번호표 순서를 봄
//     검사 순서와 안내 문구는 예전 그대로
@Service
public class ChatService {

	private static final int MAX_TEXT = 50; // 말풍선이라 짧게 (입력칸 maxLength 50 과 같게)
	private static final int PLACE_LIMIT = 10; // 장소별 대화 정원 (선착순 10명까지 말하기 가능, 11번째부터는 보이되 말하기 제한)
	private static final long CHAT_COOLDOWN_MS = 3000L; // 도배 방지: 3초 내 연속 전송 제한
	private static final long LISTEN_CACHE_MS = 5000L; // 입장 시 연속 구독(3개 토픽 + 초기 조회) DB 중복 조회 완화
	private static final long BANNED_CACHE_MS = 10000L; // 금칙어 목록 단기 캐시 (10초)

	private ChatDAO dao;
	private JwtUtil jwt;
	private MemberDAO memberDAO;
	private ChatPresenceStore store;
	// 같은 웹소켓 연결의 join · move · leave 가 동시에 처리돼도 꼬이지 않게 연결마다 자물쇠
	// (한 연결은 항상 한 서버에만 붙어 있어서 이 서버 안의 자물쇠로 충분)
	private Map<String, Object> locks = new ConcurrentHashMap<>();
	private volatile List<String> cachedBannedWords = List.of();
	private volatile long bannedWordsLoadedAt = 0L;

	// move 처리 결과 (장소 변경 여부를 함께 돌려줘서 명단 방송 누락 방지)
	public static class MoveResult {
		private final ChatPlayerDTO player;
		private final boolean placeChanged;

		public MoveResult(ChatPlayerDTO player, boolean placeChanged) {
			this.player = player;
			this.placeChanged = placeChanged;
		}

		public ChatPlayerDTO getPlayer() { return player; }
		public boolean isPlaceChanged() { return placeChanged; }
	}

	public ChatService(ChatDAO dao, JwtUtil jwt, MemberDAO memberDAO, ChatPresenceStore store) {
		this.dao = dao;
		this.jwt = jwt;
		this.memberDAO = memberDAO;
		this.store = store;
	}

	private Object lockOf(String sessionId) {
		return locks.computeIfAbsent(sessionId, k -> new Object());
	}

	// 토큰 → 지금도 쓸 수 있는 회원 번호 (없거나 가짜 · 탈퇴 · 토큰 받은 뒤 비밀번호가 바뀌었으면 null)
	// ※ 웹소켓은 /api 문지기(ActiveMemberValidator)를 안 거쳐서 여기서 같은 검사를 한 번 더 함
	private Integer activeMemberId(String token) {
		if (token == null || token.isEmpty()) return null;
		DecodedJWT t;
		int memberId;
		try {
			t = jwt.verifyToken(token);
			memberId = Integer.parseInt(t.getSubject());
		} catch (Exception e) {
			return null;
		}
		MemberDTO member = memberDAO.selectById(memberId);
		if (member == null || !"ACTIVE".equals(member.getStatus())) return null;
		String pv = t.getClaim("pv").asString();
		if (pv == null || !pv.equals(JwtUtil.passwordVersion(member.getPassword()))) return null;
		return memberId;
	}

	public String send(String sessionId, String countryCode,ChatDTO dto) {
		Integer memberId = activeMemberId(dto.getToken());
		if(memberId == null) {
			return "로그인한 회원만 말할 수 있어요.";
		}

		// 이 나라 마을에 들어와 있는(join 할 때 DB로 나라를 확인한) 회원인지
		ChatPlayerDTO me = store.load(store.gid(sessionId));
		if (me != null && me.getMemberId() < 0 && countryCode.equals(me.getCountryCode())) {
			// 손님으로 남아 있음 = 로그인했지만 지금 하는 인생은 비회원 인생 (회원에게 진행 중인 인생이 이미 있으면 안 옮겨짐)
			return "로그인 전에 시작한 비회원 인생이라 말할 수 없어요.";
		}
		if (me == null || me.getMemberId() != memberId || !countryCode.equals(me.getCountryCode())) {
			return "지금 살고 있는 나라 마을에서만 말할 수 있어요.";
		}

		// 집 안에서는 다른 사람이 안 보여서 말풍선도 못 봄 → 저장도 안 함
		if ("home".equals(me.getPlace())) {
			return "집 안에서는 말할 수 없어요. 밖으로 나가 주세요.";
		}

		// 같은 장소 선착순 10명 안에 들지 못하면 말하기 차단 (11번째부터 대기, 화면에는 계속 보임)
		if (!isWithinPlaceLimit(me)) {
			return "이 장소는 대화 인원(" + PLACE_LIMIT + "명)이 가득 차서 말할 수 없어요. 앞사람이 나가면 자동으로 참여돼요.";
		}

		// 인생이 끝났으면(엔딩 장면 등) 더 말할 수 없음
		if (dao.countMemberLife(memberId, countryCode) == 0) {
			return "지금 살고 있는 인생에서만 말할 수 있어요.";
		}

		String nickname = dao.selectNickname(memberId);
		if(nickname == null) {
			return "로그인한 회원만 말할 수 있어요.";
		}

		String content = dto.getContent() == null ? "" : dto.getContent().trim();
		if(content.isEmpty()) return "한마디를 적어 주세요.";
		if(content.length() > MAX_TEXT) return "50자까지 쓸 수 있어요.";

		// 금칙어: 띄어쓰기·대소문자를 빼고 비교 ("바 보", "AD" 도 걸림)
		String plain = content.replaceAll("\\s", "").toLowerCase();
		for(String word : getBannedWords()) {
			String w = word.replaceAll("\\s", "").toLowerCase();
			if (!w.isEmpty() && plain.contains(w)) return "쓸 수 없는 말이 들어 있어요.";
		}

		// 도배 방지: 같은 회원이 3초 안에 연속 전송하면 거절
		// Redis SET NX PX 3000 = "없을 때만 3초짜리 표시를 남김" → 서버가 여러 대여도 한 번에 한 명만 통과
		if (!store.tryCooldown(memberId, CHAT_COOLDOWN_MS)) {
			return "잠시 뒤에 다시 말해 주세요. (3초 제한)";
		}

		dto.setCountryCode(countryCode);
		dto.setMemberId(memberId);
		dto.setNickname(nickname);
		dto.setContent(content);
		dto.setToken(null);
		dao.insertChat(dto);
		dto.setCreatedAt(LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")));
		return null;
	}

	// 마을 입장 → 명단을 다시 보내야 할 나라 코드 목록을 돌려줌 (입장 실패 시 빈 Set)
	public Set<String> join(String sessionId, String countryCode, ChatPlayerDTO dto) {
		String gid = store.gid(sessionId);
		synchronized (lockOf(sessionId)) {
			// 이미 같은 연결·같은 나라에 입장한 같은 사람이 나이·코스튬만 갱신하는 경우 DB 재조회 없이 바로 반영
			ChatPlayerDTO old = store.load(gid);
			Integer tokenMemberId = jwt.memberIdOf(dto.getToken());
			boolean sameExisting = old != null
					&& countryCode.equals(old.getCountryCode())
					&& (tokenMemberId == null ? old.getMemberId() < 0 : old.getMemberId() == tokenMemberId);
			if (sameExisting) {
				String prevClient = old.getClientId();
				old.setAge(fixAge(dto.getAge()));
				old.setGender(fixGender(dto.getGender()));
				old.setCostume(dto.getCostume());
				if (dto.getClientId() != null) old.setClientId(dto.getClientId());
				setPosition(old, dto);
				if (prevClient != null && !prevClient.equals(old.getClientId())) {
					// 창 표시(clientId)가 바뀌었으면 예전 표시 모음에서 빼려고 새로 저장
					ChatPlayerDTO before = new ChatPlayerDTO();
					before.setCountryCode(old.getCountryCode());
					before.setMemberId(old.getMemberId());
					before.setClientId(prevClient);
					store.create(gid, old, before);
				} else if (!store.update(gid, old)) {
					return Set.of(); // 그사이 다른 탭이 들어와서 이 연결이 빠짐
				}
				return Set.of(countryCode);
			}

			// 최초 입장·나라 이동·비회원→회원 전환은 DB로 활성 회원·비밀번호 버전(pv)·인생 소속을 모두 검증
			Integer memberId = activeMemberId(dto.getToken());

			String nickname;
			if(memberId != null) {
				nickname = dao.selectNickname(memberId);
				if(nickname == null) return Set.of();
				if(dao.countMemberLife(memberId, countryCode) == 0) return Set.of();
			} else {
				if(dto.getMemberId() >= 0) return Set.of();
				if(dto.getGuestToken() == null || dao.countGuestLife(dto.getGuestToken(), countryCode) == 0) return Set.of();
				memberId = dto.getMemberId();
				nickname="손님";
			}

			dto.setMemberId(memberId);
			dto.setNickname(nickname);
			dto.setCountryCode(countryCode);
			dto.setAge(fixAge(dto.getAge()));
			dto.setGender(fixGender(dto.getGender()));
			dto.setToken(null);
			dto.setGuestToken(null);
			// 같은 나라·같은 장소에서 비회원→회원 전환처럼 재입장한 경우 기존 줄 선 순번 유지, 그 외엔 새 순번 발급
			// (v3 수정) 예전에는 place 를 null 로 지운 뒤 같은 dto 로 위치를 정해서, 처음 입장하면 보낸 장소와 상관없이
			//           항상 "home"(집)으로 등록됐음 → 보낸 위치를 먼저 따로 떼어 두고 그 위치로 정함
			ChatPlayerDTO pos = new ChatPlayerDTO();
			pos.setPlace(dto.getPlace());
			pos.setX(dto.getX());
			pos.setDir(dto.getDir());
			pos.setWalking(dto.isWalking());
			String nextPlace = fixPlace(dto.getPlace());
			if (old != null && countryCode.equals(old.getCountryCode()) && nextPlace.equals(old.getPlace()) && old.getPlaceSeq() > 0) {
				dto.setPlace(nextPlace);
				dto.setPlaceSeq(old.getPlaceSeq());
			} else {
				dto.setPlace(null);
				dto.setPlaceSeq(0);
			}
			setPosition(dto, pos);

			Set<String> refresh = new HashSet<>();
			refresh.add(countryCode);
			// 이민 등으로 같은 연결이 다른 나라에서 옮겨 왔으면 예전 나라 명단도 새로 고침
			if (old != null && old.getCountryCode() != null && !countryCode.equals(old.getCountryCode())) {
				refresh.add(old.getCountryCode());
			}
			// 같은 회원이 탭을 여러 개 열면 마지막에 들어온 탭 하나만 남기고, 예전 탭이 있던 나라 명단도 새로 고침
			// (다른 서버에 붙어 있는 탭이어도 Redis 에서 같이 빠짐)
			if (memberId > 0) {
				refresh.addAll(removeOtherSessions(memberId, gid));
			}
			store.create(gid, dto, old);
			return refresh;
		}
	}

	// 비회원으로 마을에 들어왔다가 로그인한 경우 → 명단의 손님을 회원(닉네임)으로 바꾸고 갱신할 나라 목록 반환
	// (화면이 다시 join 을 못 보냈어도 말하기 전에 여기서 한 번 더 맞춰 줌)
	public Set<String> upgradeGuest(String sessionId, String countryCode, String token) {
		String gid = store.gid(sessionId);
		synchronized (lockOf(sessionId)) {
			ChatPlayerDTO me = store.load(gid);
			if (me == null || me.getMemberId() >= 0 || !countryCode.equals(me.getCountryCode())) return Set.of();
			Integer memberId = activeMemberId(token);
			if (memberId == null || dao.countMemberLife(memberId, countryCode) == 0) return Set.of();
			String nickname = dao.selectNickname(memberId);
			if (nickname == null) return Set.of();
			Set<String> refresh = new HashSet<>(removeOtherSessions(memberId, gid));
			refresh.add(countryCode);
			me.setMemberId(memberId);
			me.setNickname(nickname);
			if (!store.update(gid, me)) return Set.of();
			return refresh;
		}
	}

	// 같은 회원의 다른 탭 연결을 명단에서 빼고, 그 탭들이 있던 나라 코드 목록을 돌려줌
	private Set<String> removeOtherSessions(int memberId, String keepGid) {
		Set<String> countries = new HashSet<>();
		for (Map.Entry<String, ChatPlayerDTO> e : store.ofMember(memberId).entrySet()) {
			if (e.getKey().equals(keepGid)) continue;
			ChatPlayerDTO removed = store.remove(e.getKey());
			if (removed != null && removed.getCountryCode() != null) {
				countries.add(removed.getCountryCode());
			}
		}
		return countries;
	}

	// 이 나라 채팅방을 들을 수 있는지 (지금 그 나라에서 살고 있는 회원·비회원만)
	// 입장 시 3개 토픽 구독 + 초기 명단 조회가 연속 호출되므로 통과 결과만 5초간 기억해 DB 커넥션 폭주를 방지
	// (Redis 에 기억 → 서버가 여러 대여도 같이 씀, 5초 뒤 Redis 가 알아서 지움)
	public boolean canListen(String countryCode, String token, String guestToken) {
		if (countryCode == null || countryCode.isEmpty()) return false;
		String cacheKey = countryCode + "|" + (token == null ? "" : token) + "|" + (guestToken == null ? "" : guestToken);
		if (store.listenCached(cacheKey)) {
			return true;
		}
		Integer memberId = activeMemberId(token);
		boolean ok = (memberId != null && dao.countMemberLife(memberId, countryCode) > 0)
				|| (guestToken != null && dao.countGuestLife(guestToken, countryCode) > 0);
		if (ok) {
			store.cacheListen(cacheKey, LISTEN_CACHE_MS);
		}
		return ok;
	}

	private List<String> getBannedWords() {
		long now = System.currentTimeMillis();
		if (now - bannedWordsLoadedAt > BANNED_CACHE_MS) {
			List<String> words = dao.selectBannedWords();
			cachedBannedWords = words == null ? List.of() : words;
			bannedWordsLoadedAt = now;
		}
		return cachedBannedWords;
	}

	public MoveResult move(String sessionId, String countryCode, ChatPlayerDTO dto) {
		String gid = store.gid(sessionId);
		synchronized (lockOf(sessionId)) {
			ChatPlayerDTO me = store.load(gid);
			if (me == null || !countryCode.equals(me.getCountryCode())) return null;
			String prevPlace = me.getPlace();
			setPosition(me, dto);
			boolean placeChanged = !me.getPlace().equals(prevPlace);
			if (!store.update(gid, me)) return null; // 그사이 다른 탭 입장으로 빠짐 → 되살리지 않음
			return new MoveResult(me, placeChanged);
		}
	}

	public String leave(String sessionId) {
		String gid = store.gid(sessionId);
		ChatPlayerDTO old;
		synchronized (lockOf(sessionId)) {
			old = store.remove(gid);
		}
		locks.remove(sessionId);
		return old == null ? null : old.getCountryCode();
	}

	// 브라우저 종료·로그아웃 beacon 요청 시 해당 연결(clientId)만 정확히 접속 해제
	// (beacon 이 다른 서버로 가도 Redis 에서 찾아서 지움)
	public Set<String> leaveByClientId(String clientId) {
		Set<String> countries = new HashSet<>();
		for (String gid : store.ofClient(clientId).keySet()) {
			ChatPlayerDTO removed = store.remove(gid);
			if (removed != null && removed.getCountryCode() != null) {
				countries.add(removed.getCountryCode());
			}
		}
		return countries;
	}

	// 같은 나라 접속자 목록을 장소 입장 순번(placeSeq) 오름차순으로 정렬해 반환 (모든 화면이 같은 선착순 10명 순서를 보게 함)
	public List<ChatPlayerDTO> players(String countryCode) {
		List<ChatPlayerDTO> list = new ArrayList<>(store.inCountry(countryCode).values());
		list.sort(Comparator.comparingLong(ChatPlayerDTO::getPlaceSeq));
		return list;
	}

	// 같은 나라·같은 장소에서 내 앞에 줄 선 인원이 PLACE_LIMIT(10)명 미만인지 확인
	private boolean isWithinPlaceLimit(ChatPlayerDTO me) {
		Set<Integer> aheadIds = new HashSet<>();
		for (ChatPlayerDTO p : store.inCountry(me.getCountryCode()).values()) {
			if (p.getMemberId() == me.getMemberId()) continue;
			if (me.getPlace().equals(p.getPlace()) && p.getPlaceSeq() < me.getPlaceSeq()) {
				aheadIds.add(p.getMemberId());
			}
		}
		return aheadIds.size() < PLACE_LIMIT;
	}

	private String fixPlace(String place) {
		return place == null || place.isEmpty() || place.length() > 20 ? "home" : place;
	}

	private void setPosition(ChatPlayerDTO me, ChatPlayerDTO pos) {
		String prevPlace = me.getPlace();
		String nextPlace = fixPlace(pos.getPlace());
		// 처음 입장하거나 다른 장소로 이동하면 그 장소 맨 뒤 순번을 새로 부여 (갔다 오면 다시 줄 섬)
		// Redis INCR 로 발급 → 서버가 여러 대여도 번호가 겹치지 않음
		if (!nextPlace.equals(prevPlace) || me.getPlaceSeq() == 0) {
			me.setPlaceSeq(store.nextSeq());
		}
		me.setPlace(nextPlace);
		me.setX(Math.max(0, Math.min(100, pos.getX())));
		me.setDir("left".equals(pos.getDir()) ? "left" : "right");
		me.setWalking(pos.isWalking());
	}

	private int fixAge(int age) {
		return age < 0 || age > 150 ? 0 : age;
	}

	private String fixGender(String gender) {
		return "F".equals(gender) ? "F" : "M";
	}

}
