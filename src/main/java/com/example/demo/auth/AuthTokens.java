package com.example.demo.auth;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import com.example.demo.commons.JwtUtil;
import com.example.demo.member.MemberDTO;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// 로그인에 성공했을 때 토큰 두 개를 같이 만들어 주는 곳
//   Access 토큰  : JWT, 30분, 응답 본문(token)으로 줌 → 화면이 Authorization 헤더에 붙여 씀
//   Refresh 토큰 : 랜덤 문자열, 14일, HttpOnly 쿠키로만 줌 → 자바스크립트가 읽을 수 없음
// 쿠키 경로는 /api/auth 로 좁혀서 다른 API 요청에는 쿠키가 따라가지 않게 함
@Component
public class AuthTokens {

	public static final String COOKIE = "rt";
	private static final String COOKIE_PATH = "/api/auth";

	private final JwtUtil jwt;
	private final RefreshTokenService refresh;
	private final boolean secure;
	private final String sameSite;

	public AuthTokens(JwtUtil jwt, RefreshTokenService refresh,
			@Value("${auth.cookie.secure:false}") boolean secure,
			@Value("${auth.cookie.same-site:Lax}") String sameSite) {
		this.jwt = jwt;
		this.refresh = refresh;
		this.secure = secure;
		this.sameSite = sameSite;
	}

	// 로그인 결과: 화면에 줄 Access 토큰 + 로그인 최종 만료 시각(ms)
	public record Login(String accessToken, long loginExpiresAt) {}

	// 로그인 성공 → Access 토큰 만들고, Refresh 토큰은 쿠키로 심음
	public Login login(MemberDTO member, HttpServletResponse response) {
		String pv = JwtUtil.passwordVersion(member.getPassword());
		String access = jwt.createToken(String.valueOf(member.getMemberId()), member.getMemberRole(), pv);
		RefreshTokenService.Issued rt = refresh.issue(member.getMemberId(), pv);
		setCookie(response, rt);
		return new Login(access, rt.expiresAt());
	}

	public void setCookie(HttpServletResponse response, RefreshTokenService.Issued rt) {
		long maxAgeSec = Math.max(1, (rt.expiresAt() - System.currentTimeMillis()) / 1000);
		ResponseCookie c = ResponseCookie.from(COOKIE, rt.token())
				.httpOnly(true)
				.secure(secure)
				.sameSite(sameSite)
				.path(COOKIE_PATH)
				.maxAge(Duration.ofSeconds(maxAgeSec))
				.build();
		response.addHeader(HttpHeaders.SET_COOKIE, c.toString());
	}

	public void clearCookie(HttpServletResponse response) {
		ResponseCookie c = ResponseCookie.from(COOKIE, "")
				.httpOnly(true)
				.secure(secure)
				.sameSite(sameSite)
				.path(COOKIE_PATH)
				.maxAge(0)
				.build();
		response.addHeader(HttpHeaders.SET_COOKIE, c.toString());
	}

	public static String readCookie(HttpServletRequest request) {
		Cookie[] cookies = request.getCookies();
		if (cookies == null) return null;
		for (Cookie c : cookies) {
			if (COOKIE.equals(c.getName())) return c.getValue();
		}
		return null;
	}
}
