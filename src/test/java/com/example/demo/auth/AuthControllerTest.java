package com.example.demo.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.auth0.jwt.interfaces.DecodedJWT;
import com.example.demo.TestRedis;
import com.example.demo.commons.JwtUtil;
import com.example.demo.member.MemberDAO;
import com.example.demo.member.MemberDTO;

import jakarta.servlet.http.Cookie;

// 로그인 → 쿠키 → /api/auth/refresh → /api/auth/logout 흐름을 실제 Redis + HTTP(MockMvc)로 확인
class AuthControllerTest {

	TestRedis t;
	MockMvc mvc;
	JwtUtil jwt;
	AuthTokens tokens;
	MemberDAO memberDAO;
	MemberDTO member;

	@BeforeEach
	void setUp() {
		t = new TestRedis();
		jwt = new JwtUtil(1_800_000L, "test-secret-for-junit-only-0123456789");
		RefreshTokenService rts = new RefreshTokenService(t.redis, 14L * 24 * 3600 * 1000, 0L);
		tokens = new AuthTokens(jwt, rts, true, "Lax");
		memberDAO = mock(MemberDAO.class);
		member = new MemberDTO();
		member.setMemberId(42);
		member.setNickname("민승");
		member.setMemberRole("USER");
		member.setStatus("ACTIVE");
		member.setPassword("$2a$10$hash-v1");
		when(memberDAO.selectById(anyInt())).thenAnswer(inv -> (int) inv.getArgument(0) == 42 ? member : null);
		mvc = MockMvcBuilders.standaloneSetup(new AuthController(rts, tokens, jwt, memberDAO)).build();
	}

	@AfterEach
	void tearDown() {
		if (t != null) t.close();
	}

	private String loginCookie() {
		MockHttpServletResponse resp = new MockHttpServletResponse();
		AuthTokens.Login login = tokens.login(member, resp);
		DecodedJWT access = jwt.verifyToken(login.accessToken());
		assertThat(access.getSubject()).isEqualTo("42");
		long life = access.getExpiresAt().getTime() - access.getIssuedAt().getTime();
		assertThat(life).isEqualTo(1_800_000L); // Access 30분
		return cookieValue(resp.getHeader("Set-Cookie"));
	}

	private static String cookieValue(String setCookie) {
		assertThat(setCookie).startsWith("rt=");
		return setCookie.substring(3, setCookie.indexOf(';'));
	}

	@Test
	void 로그인_쿠키는_HttpOnly_Secure_SameSite_경로제한() {
		MockHttpServletResponse resp = new MockHttpServletResponse();
		tokens.login(member, resp);
		String sc = resp.getHeader("Set-Cookie");
		assertThat(sc).contains("HttpOnly").contains("Secure").contains("SameSite=Lax").contains("Path=/api/auth")
				.contains("Max-Age=");
	}

	@Test
	void DB에서_역할이_비어있어도_refresh는_500이_아니다() throws Exception {
		String rt1 = loginCookie();
		member.setMemberRole(null); // 예전 selectById 처럼 MEMBER_ROLE 을 안 읽어 온 경우
		mvc.perform(post("/api/auth/refresh").cookie(new Cookie("rt", rt1)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.token").exists());
	}

	@Test
	void refresh_하면_새_Access와_새_쿠키를_받고_옛_쿠키는_못쓴다() throws Exception {
		String rt1 = loginCookie();

		MvcResult r = mvc.perform(post("/api/auth/refresh").cookie(new Cookie("rt", rt1)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.nickname").value("민승"))
				.andExpect(jsonPath("$.memberRole").value("USER"))
				.andReturn();
		String body = r.getResponse().getContentAsString();
		assertThat(body).contains("\"token\"").contains("loginExpiresAt");
		String rt2 = cookieValue(r.getResponse().getHeader("Set-Cookie"));
		assertThat(rt2).isNotEqualTo(rt1);

		// 옛 쿠키 재사용 → 401, 그리고 (유예 0초라) 새 쿠키까지 무효
		mvc.perform(post("/api/auth/refresh").cookie(new Cookie("rt", rt1))).andExpect(status().isUnauthorized());
		mvc.perform(post("/api/auth/refresh").cookie(new Cookie("rt", rt2))).andExpect(status().isUnauthorized());
	}

	@Test
	void 쿠키가_없으면_401_그리고_쿠키_지우기() throws Exception {
		MvcResult r = mvc.perform(post("/api/auth/refresh")).andExpect(status().isUnauthorized()).andReturn();
		assertThat(r.getResponse().getHeader("Set-Cookie")).contains("Max-Age=0");
	}

	@Test
	void 비밀번호가_바뀌면_refresh_실패하고_다른기기도_끊긴다() throws Exception {
		String a = loginCookie();
		String b = loginCookie();
		member.setPassword("$2a$10$hash-v2"); // 비밀번호 변경
		mvc.perform(post("/api/auth/refresh").cookie(new Cookie("rt", a))).andExpect(status().isUnauthorized());
		member.setPassword("$2a$10$hash-v1"); // 되돌려도
		mvc.perform(post("/api/auth/refresh").cookie(new Cookie("rt", b))).andExpect(status().isUnauthorized());
	}

	@Test
	void 탈퇴하면_refresh_실패() throws Exception {
		String a = loginCookie();
		member.setStatus("WITHDRAWN");
		mvc.perform(post("/api/auth/refresh").cookie(new Cookie("rt", a))).andExpect(status().isUnauthorized());
	}

	@Test
	void 로그아웃하면_그_쿠키는_끝() throws Exception {
		String a = loginCookie();
		MvcResult r = mvc.perform(post("/api/auth/logout").cookie(new Cookie("rt", a))).andExpect(status().isOk())
				.andReturn();
		assertThat(r.getResponse().getHeader("Set-Cookie")).contains("Max-Age=0");
		mvc.perform(post("/api/auth/refresh").cookie(new Cookie("rt", a))).andExpect(status().isUnauthorized());
	}
}
