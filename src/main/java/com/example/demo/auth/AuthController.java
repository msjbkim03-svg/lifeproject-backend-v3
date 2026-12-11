package com.example.demo.auth;

import java.util.HashMap;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.demo.commons.JwtUtil;
import com.example.demo.member.MemberDAO;
import com.example.demo.member.MemberDTO;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// Access 토큰이 만료됐을 때 새로 받는 곳 + 로그아웃
// ※ 이 주소들은 Authorization 헤더를 보지 않고 HttpOnly 쿠키(rt)만 봄
//    → WebConfig 에서 LoginValidator·ActiveMemberValidator 대상에서 뺌
@RestController
@RequestMapping("/api/auth")
public class AuthController {

	private final RefreshTokenService refresh;
	private final AuthTokens tokens;
	private final JwtUtil jwt;
	private final MemberDAO memberDAO;

	public AuthController(RefreshTokenService refresh, AuthTokens tokens, JwtUtil jwt, MemberDAO memberDAO) {
		this.refresh = refresh;
		this.tokens = tokens;
		this.jwt = jwt;
		this.memberDAO = memberDAO;
	}

	// POST /api/auth/refresh
	// 1. 쿠키의 Refresh 토큰을 꺼내서 바로 지움 (한 번만 쓸 수 있음)
	// 2. 회원이 아직 ACTIVE 이고 비밀번호가 그대로인지 DB 로 확인
	// 3. 새 Access 토큰 + 새 Refresh 토큰(쿠키) 발급 (최종 만료 시각은 처음 로그인 때 그대로)
	@PostMapping("/refresh")
	public ResponseEntity<Map<String, Object>> refresh(HttpServletRequest request, HttpServletResponse response) {
		RefreshTokenService.Owner owner = refresh.consume(AuthTokens.readCookie(request));
		if (owner == null) {
			return fail(response);
		}

		MemberDTO member = memberDAO.selectById(owner.memberId());
		if (member == null || !"ACTIVE".equals(member.getStatus())) {
			return fail(response);
		}
		String pv = JwtUtil.passwordVersion(member.getPassword());
		if (owner.pv() == null || !owner.pv().equals(pv)) {
			// 비밀번호가 바뀌었음 → 다른 기기의 로그인도 모두 끊음
			refresh.revokeAll(owner.memberId());
			return fail(response);
		}

		RefreshTokenService.Issued next;
		try {
			next = refresh.issue(owner.memberId(), pv, owner.expiresAt());
		} catch (IllegalArgumentException e) {
			return fail(response); // 마침 최종 만료 시각이 지남
		}
		tokens.setCookie(response, next);
		String access = jwt.createToken(String.valueOf(member.getMemberId()), member.getMemberRole(), pv);
		// Map.of 는 값에 null 이 있으면 에러라서 HashMap 사용 (닉네임·역할이 비어 있어도 안전)
		Map<String, Object> body = new HashMap<>();
		body.put("token", access);
		body.put("nickname", member.getNickname());
		body.put("memberRole", member.getMemberRole());
		body.put("loginExpiresAt", next.expiresAt());
		return ResponseEntity.ok(body);
	}

	// POST /api/auth/logout  → 이 브라우저의 Refresh 토큰을 지우고 쿠키도 지움
	@PostMapping("/logout")
	public ResponseEntity<Map<String, Object>> logout(HttpServletRequest request, HttpServletResponse response) {
		refresh.revoke(AuthTokens.readCookie(request));
		tokens.clearCookie(response);
		return ResponseEntity.ok(Map.of("message", "로그아웃했어요."));
	}

	private ResponseEntity<Map<String, Object>> fail(HttpServletResponse response) {
		tokens.clearCookie(response);
		return ResponseEntity.status(401).body(Map.of("message", "로그인이 만료됐어요. 다시 로그인해 주세요."));
	}
}
