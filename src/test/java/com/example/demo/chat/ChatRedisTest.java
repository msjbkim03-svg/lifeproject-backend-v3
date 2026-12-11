package com.example.demo.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.demo.TestRedis;
import com.example.demo.commons.JwtUtil;
import com.example.demo.member.MemberDAO;
import com.example.demo.member.MemberDTO;

// 채팅 상태가 Redis 로 옮겨졌는지 "서버 2대(A, B)"를 흉내 내서 확인
// A, B 는 서로 다른 ChatService · ChatPresenceStore(서버id) 지만 같은 Redis 를 씀
class ChatRedisTest {

	TestRedis t;
	JwtUtil jwt;
	ChatDAO dao;
	MemberDAO memberDAO;
	ChatPresenceStore storeA, storeB;
	ChatService a, b;
	Map<Integer, MemberDTO> members = new HashMap<>();

	@BeforeEach
	void setUp() {
		t = new TestRedis();
		jwt = new JwtUtil(1_800_000L, "test-secret-for-junit-only-0123456789");
		dao = mock(ChatDAO.class);
		memberDAO = mock(MemberDAO.class);
		when(dao.countMemberLife(anyInt(), anyString())).thenAnswer(inv -> "KOR".equals(inv.getArgument(1)) ? 1 : 0);
		when(dao.countGuestLife(anyString(), anyString())).thenAnswer(inv -> "KOR".equals(inv.getArgument(1)) ? 1 : 0);
		when(dao.selectNickname(anyInt())).thenAnswer(inv -> "회원" + inv.getArgument(0));
		when(dao.selectBannedWords()).thenReturn(List.of("바보"));
		when(memberDAO.selectById(anyInt())).thenAnswer(inv -> members.computeIfAbsent(inv.getArgument(0), id -> {
			MemberDTO m = new MemberDTO();
			m.setMemberId(id);
			m.setStatus("ACTIVE");
			m.setPassword("hash" + id);
			return m;
		}));
		storeA = new ChatPresenceStore(t.redis, "nodeA", false);
		storeB = new ChatPresenceStore(t.redis, "nodeB", false);
		a = new ChatService(dao, jwt, memberDAO, storeA);
		b = new ChatService(dao, jwt, memberDAO, storeB);
	}

	@AfterEach
	void tearDown() {
		if (t != null) t.close();
	}

	private String token(int id) {
		return jwt.createToken(String.valueOf(id), "USER", JwtUtil.passwordVersion("hash" + id));
	}

	private ChatPlayerDTO me(int id, String place) {
		ChatPlayerDTO p = new ChatPlayerDTO();
		p.setToken(token(id));
		p.setMemberId(id);
		p.setAge(20);
		p.setGender("F");
		p.setPlace(place);
		p.setX(30);
		p.setDir("left");
		p.setClientId("client-" + id);
		Map<String, String> costume = new HashMap<>();
		costume.put("hair", "h1");
		costume.put("hat", null);
		p.setCostume(costume);
		return p;
	}

	private ChatDTO say(int id, String text) {
		ChatDTO d = new ChatDTO();
		d.setToken(token(id));
		d.setContent(text);
		return d;
	}

	@Test
	void 서버_A와_B에_붙은_사람이_같은_명단을_본다() {
		assertThat(a.join("s1", "KOR", me(1, "park"))).containsExactly("KOR");
		assertThat(b.join("s2", "KOR", me(2, "park"))).containsExactly("KOR");

		List<ChatPlayerDTO> fromA = a.players("KOR");
		List<ChatPlayerDTO> fromB = b.players("KOR");
		assertThat(fromA).extracting(ChatPlayerDTO::getMemberId).containsExactly(1, 2); // 번호표 순서
		assertThat(fromB).extracting(ChatPlayerDTO::getMemberId).containsExactly(1, 2);
		ChatPlayerDTO p1 = fromB.get(0);
		assertThat(p1.getNickname()).isEqualTo("회원1");
		assertThat(p1.getGender()).isEqualTo("F");
		assertThat(p1.getDir()).isEqualTo("left");
		assertThat(p1.getX()).isEqualTo(30.0);
		assertThat(p1.getCostume()).containsEntry("hair", "h1").containsEntry("hat", null);
		assertThat(p1.getPlaceSeq()).isLessThan(fromB.get(1).getPlaceSeq());
	}

	@Test
	void 같은_회원이_다른_서버에서_탭을_또_열면_예전_탭은_빠진다() {
		a.join("s1", "KOR", me(1, "park"));
		Set<String> refresh = b.join("s9", "KOR", me(1, "park"));
		assertThat(refresh).contains("KOR");
		assertThat(a.players("KOR")).hasSize(1);
		// A 쪽 옛 연결이 늦게 움직여도 되살아나지 않음
		assertThat(a.move("s1", "KOR", me(1, "shop"))).isNull();
		assertThat(b.players("KOR")).hasSize(1);
	}

	@Test
	void 선착순_10명_정원은_서버가_달라도_같이_센다() {
		for (int i = 1; i <= 11; i++) {
			ChatService s = i % 2 == 0 ? a : b;
			s.join("s" + i, "KOR", me(i, "park"));
		}
		assertThat(a.send("s2", "KOR", say(2, "안녕"))).isNull(); // 2번째로 온 사람 → 말하기 가능
		String full = b.send("s11", "KOR", say(11, "안녕")); // 11번째 (B 서버)
		assertThat(full).contains("가득 차서");
		// 앞사람 한 명이 나가면 11번째가 자동으로 참여
		b.leave("s1");
		assertThat(b.send("s11", "KOR", say(11, "이제 돼요"))).isNull();
	}

	@Test
	void 도배_3초_제한은_서버가_달라도_막힌다() {
		a.join("s1", "KOR", me(1, "park"));
		assertThat(a.send("s1", "KOR", say(1, "하나"))).isNull();
		// 같은 회원이 다른 서버(B)의 새 탭에서 바로 보내도
		b.join("s1b", "KOR", me(1, "park"));
		assertThat(b.send("s1b", "KOR", say(1, "둘"))).contains("3초");
	}

	@Test
	void 도배_제한은_동시에_보내도_딱_한번만_통과() throws Exception {
		a.join("s1", "KOR", me(1, "park"));
		ExecutorService pool = Executors.newFixedThreadPool(10);
		CountDownLatch go = new CountDownLatch(1);
		AtomicInteger ok = new AtomicInteger();
		for (int i = 0; i < 10; i++) {
			pool.submit(() -> {
				go.await();
				if (a.send("s1", "KOR", say(1, "동시")) == null) ok.incrementAndGet();
				return null;
			});
		}
		go.countDown();
		pool.shutdown();
		assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
		assertThat(ok.get()).isEqualTo(1);
		verify(dao, times(1)).insertChat(org.mockito.ArgumentMatchers.any());
	}

	@Test
	void 예전_안내문구와_검사순서가_그대로다() {
		assertThat(a.send("x", "KOR", say(1, "hi"))).isEqualTo("지금 살고 있는 나라 마을에서만 말할 수 있어요.");
		a.join("s1", "KOR", me(1, "home"));
		assertThat(a.send("s1", "KOR", say(1, "hi"))).isEqualTo("집 안에서는 말할 수 없어요. 밖으로 나가 주세요.");
		a.move("s1", "KOR", me(1, "park"));
		assertThat(a.send("s1", "KOR", say(1, "   "))).isEqualTo("한마디를 적어 주세요.");
		assertThat(a.send("s1", "KOR", say(1, "가".repeat(51)))).isEqualTo("50자까지 쓸 수 있어요.");
		assertThat(a.send("s1", "KOR", say(1, "바 보"))).isEqualTo("쓸 수 없는 말이 들어 있어요.");
		ChatDTO noToken = say(1, "hi");
		noToken.setToken(null);
		assertThat(a.send("s1", "KOR", noToken)).isEqualTo("로그인한 회원만 말할 수 있어요.");
		ChatDTO ok = say(1, "안녕");
		assertThat(a.send("s1", "KOR", ok)).isNull();
		assertThat(ok.getNickname()).isEqualTo("회원1");
		assertThat(ok.getToken()).isNull(); // 방송에 토큰이 섞이지 않게
	}

	@Test
	void 움직이면_다른_서버에서도_보이고_장소를_바꾸면_새_번호표() {
		a.join("s1", "KOR", me(1, "park"));
		long seq1 = b.players("KOR").get(0).getPlaceSeq();
		ChatPlayerDTO pos = me(1, "park");
		pos.setX(80);
		pos.setWalking(true);
		ChatService.MoveResult r = a.move("s1", "KOR", pos);
		assertThat(r.isPlaceChanged()).isFalse();
		ChatPlayerDTO seen = b.players("KOR").get(0);
		assertThat(seen.getX()).isEqualTo(80.0);
		assertThat(seen.isWalking()).isTrue();
		assertThat(seen.getPlaceSeq()).isEqualTo(seq1);

		r = a.move("s1", "KOR", me(1, "shop"));
		assertThat(r.isPlaceChanged()).isTrue();
		assertThat(b.players("KOR").get(0).getPlaceSeq()).isGreaterThan(seq1);
	}

	@Test
	void 창을_닫으면_beacon_이_다른_서버로_가도_빠진다() {
		a.join("s1", "KOR", me(1, "park"));
		assertThat(b.leaveByClientId("client-1")).containsExactly("KOR");
		assertThat(a.players("KOR")).isEmpty();
	}

	@Test
	void 서버가_갑자기_꺼지면_그서버_접속자는_명단에서_정리된다() {
		a.join("s1", "KOR", me(1, "park"));
		b.join("s2", "KOR", me(2, "park"));
		t.redis.delete("chat:node:nodeA"); // A 서버의 살아 있음 표시가 사라짐 (30초 지난 것과 같음)
		assertThat(b.players("KOR")).extracting(ChatPlayerDTO::getMemberId).containsExactly(2);
		assertThat(t.redis.hasKey("chat:s:nodeA:s1")).isFalse();
	}

	@Test
	void 비회원_손님도_들어오고_로그인하면_회원으로_바뀐다() {
		ChatPlayerDTO guest = me(-5, "park");
		guest.setToken(null);
		guest.setGuestToken("g-123");
		a.join("sg", "KOR", guest);
		assertThat(b.players("KOR").get(0).getNickname()).isEqualTo("손님");
		assertThat(a.send("sg", "KOR", say(7, "hi"))).isEqualTo("로그인 전에 시작한 비회원 인생이라 말할 수 없어요.");
		assertThat(a.upgradeGuest("sg", "KOR", token(7))).contains("KOR");
		ChatPlayerDTO now = b.players("KOR").get(0);
		assertThat(now.getMemberId()).isEqualTo(7);
		assertThat(now.getNickname()).isEqualTo("회원7");
	}

	@Test
	void 구독_확인은_5초동안_Redis에_기억해서_서버가_달라도_DB를_한번만_본다() {
		String tk = token(1);
		assertThat(a.canListen("KOR", tk, null)).isTrue();
		assertThat(b.canListen("KOR", tk, null)).isTrue();
		assertThat(a.canListen("KOR", tk, null)).isTrue();
		verify(dao, times(1)).countMemberLife(1, "KOR");
		assertThat(a.canListen("JPN", tk, null)).isFalse();
	}

	@Test
	void 나가면_빠지고_흔적도_지워진다() {
		a.join("s1", "KOR", me(1, "park"));
		assertThat(a.leave("s1")).isEqualTo("KOR");
		assertThat(a.players("KOR")).isEmpty();
		assertThat(t.redis.keys("chat:s:*")).isEmpty();
		assertThat(t.redis.opsForSet().size("chat:m:1")).isZero();
		assertThat(t.redis.opsForSet().size("chat:k:client-1")).isZero();
	}
}
