package com.example.demo.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.demo.TestRedis;

// Refresh 토큰 보관소를 실제 Redis 로 확인
class RefreshTokenServiceTest {

	TestRedis t;
	RefreshTokenService svc;

	@BeforeEach
	void setUp() {
		t = new TestRedis();
		svc = new RefreshTokenService(t.redis, 14L * 24 * 3600 * 1000, 0L); // 유예 0초 = 재사용 즉시 감지
	}

	@AfterEach
	void tearDown() {
		if (t != null) t.close();
	}

	@Test
	void 발급한_토큰은_한번만_쓸수있다() {
		RefreshTokenService.Issued rt = svc.issue(7, "abc");
		RefreshTokenService.Owner o = svc.consume(rt.token());
		assertThat(o).isNotNull();
		assertThat(o.memberId()).isEqualTo(7);
		assertThat(o.pv()).isEqualTo("abc");
		assertThat(o.expiresAt()).isEqualTo(rt.expiresAt());
		assertThat(svc.consume(rt.token())).isNull(); // 두 번째는 실패
	}

	@Test
	void Redis에는_원래토큰이_아니라_해시만_저장된다() {
		RefreshTokenService.Issued rt = svc.issue(7, "abc");
		assertThat(t.redis.keys("auth:rt:*")).noneMatch(k -> k.contains(rt.token()));
		assertThat(t.redis.hasKey("auth:rt:" + RefreshTokenService.hash(rt.token()))).isTrue();
		Long ttl = t.redis.getExpire("auth:rt:" + RefreshTokenService.hash(rt.token()), TimeUnit.SECONDS);
		assertThat(ttl).isBetween(14L * 24 * 3600 - 5, 14L * 24 * 3600);
	}

	@Test
	void 이미_쓴_토큰이_다시_오면_그회원의_토큰을_전부_지운다() {
		RefreshTokenService.Issued a = svc.issue(7, "abc"); // 기기 1
		RefreshTokenService.Issued b = svc.issue(7, "abc"); // 기기 2
		RefreshTokenService.Owner o = svc.consume(a.token());
		RefreshTokenService.Issued a2 = svc.issue(7, "abc", o.expiresAt()); // 정상 회전

		assertThat(svc.consume(a.token())).isNull(); // 훔친 옛 토큰 재사용
		assertThat(svc.consume(a2.token())).isNull(); // → 회전된 새 토큰도 무효
		assertThat(svc.consume(b.token())).isNull(); // → 다른 기기 토큰도 무효
	}

	@Test
	void 탭_두개가_동시에_새로받으면_10초_유예라_로그인은_유지된다() {
		RefreshTokenService withGrace = new RefreshTokenService(t.redis, 14L * 24 * 3600 * 1000, 10_000L);
		RefreshTokenService.Issued a = withGrace.issue(7, "abc");
		RefreshTokenService.Owner o = withGrace.consume(a.token()); // 탭 1 성공
		RefreshTokenService.Issued a2 = withGrace.issue(7, "abc", o.expiresAt());
		assertThat(withGrace.consume(a.token())).isNull(); // 탭 2 는 실패하지만
		assertThat(withGrace.consume(a2.token())).isNotNull(); // 탭 1 이 받은 새 토큰은 살아 있음
	}

	@Test
	void 다른_회원_토큰은_재사용감지에_휘말리지_않는다() {
		RefreshTokenService.Issued a = svc.issue(7, "abc");
		RefreshTokenService.Issued other = svc.issue(8, "zzz");
		svc.consume(a.token());
		svc.consume(a.token()); // 7번 재사용
		assertThat(svc.consume(other.token())).isNotNull();
	}

	@Test
	void 로그아웃하면_그토큰만_무효() {
		RefreshTokenService.Issued a = svc.issue(7, "abc");
		RefreshTokenService.Issued b = svc.issue(7, "abc");
		svc.revoke(a.token());
		assertThat(svc.consume(a.token())).isNull();
		assertThat(svc.consume(b.token())).isNotNull();
	}

	@Test
	void 회전해도_최종만료는_처음그대로라_시간이_지나면_끝난다() throws Exception {
		RefreshTokenService.Issued a = svc.issue(7, "abc", System.currentTimeMillis() + 300);
		RefreshTokenService.Owner o = svc.consume(a.token());
		RefreshTokenService.Issued a2 = svc.issue(7, "abc", o.expiresAt());
		assertThat(a2.expiresAt()).isEqualTo(a.expiresAt());
		Thread.sleep(400);
		assertThat(svc.consume(a2.token())).isNull();
	}

	@Test
	void 이상한_값은_그냥_무시() {
		assertThat(svc.consume(null)).isNull();
		assertThat(svc.consume("")).isNull();
		assertThat(svc.consume("x".repeat(500))).isNull();
		assertThat(svc.consume("없는토큰")).isNull();
	}

	@Test
	void 같은_토큰으로_동시에_20번_요청해도_한번만_성공() throws Exception {
		RefreshTokenService.Issued a = svc.issue(7, "abc");
		ExecutorService pool = Executors.newFixedThreadPool(20);
		CountDownLatch go = new CountDownLatch(1);
		AtomicInteger ok = new AtomicInteger();
		for (int i = 0; i < 20; i++) {
			pool.submit(() -> {
				go.await();
				if (svc.consume(a.token()) != null) ok.incrementAndGet();
				return null;
			});
		}
		go.countDown();
		pool.shutdown();
		assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
		assertThat(ok.get()).isEqualTo(1);
	}
}
