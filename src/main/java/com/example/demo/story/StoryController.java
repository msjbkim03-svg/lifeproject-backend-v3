package com.example.demo.story;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.demo.commons.JwtUtil;
import com.example.demo.engine.EngineService;
import com.example.demo.result.ResultDTO;
import com.example.demo.result.ResultService;

@RestController
public class StoryController {

	private final StoryService storyService;
	private final ResultService resultService;	// C18 결과(요약 + 인생 기록)를 이야기 재료로 씀
	private final EngineService engineService;	// 내 인생인지 확인 (비회원 주인)
	private final JwtUtil jwtUtil;

	public StoryController(StoryService storyService, ResultService resultService, EngineService engineService, JwtUtil jwtUtil) {
		this.storyService = storyService;
		this.resultService = resultService;
		this.engineService = engineService;
		this.jwtUtil = jwtUtil;
	}

	// C19 AI 인생 이야기  GET /api/story/{lifeId}?guestToken=...&scenes=16:grad,18:work,23:loss
	// 처음 부르면 Gemini로 만들어 저장(5~15초), 다음부터는 저장된 이야기를 바로 돌려줌
	// scenes: 화면이 장마다 붙이는 큰 장면 사진의 나이:장면 (그 장 글에 그 일이 꼭 나오게, 11/25)
	// 끝난 인생(ENDED)은 공유 링크·추모관에서도 누구나 볼 수 있음 (11/27 동현님)
	@GetMapping("/api/story/{lifeId}")
	// AI로 새로 만드는 건 로그인 회원 또는 그 인생의 주인만 (공개 링크로 남이 무료 한도를 쓰지 않게, 11/30 동현님)
	//   그 밖의 손님: 이미 만든 이야기는 그대로, 없으면 인생 기록으로 엮은 이야기 + needLogin
	public ResponseEntity<?> story(@PathVariable int lifeId,
			@RequestParam(required = false) String scenes,
			@RequestParam(required = false) String guestToken,
			@RequestHeader(value = "Authorization", required = false) String auth) {

		ResultDTO result = resultService.getResult(lifeId);
		if (result == null) {
			return ResponseEntity.status(404).body("인생을 찾을 수 없어요.");
		}
		if (!"ENDED".equals(result.getStatus())) {
			return ResponseEntity.badRequest().body("인생이 끝나야 이야기를 만들 수 있어요.");
		}

		Integer memberId = jwtUtil.memberIdOfHeader(auth);
		if (memberId == null && !engineService.isMyLife(lifeId, null, guestToken)) {
			try {
				StoryDTO saved = storyService.savedStory(lifeId);
				if (saved != null) {
					return ResponseEntity.ok(saved);
				}
			} catch (Exception e) {
				e.printStackTrace();
			}
			StoryDTO rec = storyService.recordStory(result, "AI가 쓴 이야기는 로그인하면 볼 수 있어요.", scenes);
			rec.setNeedLogin(true);
			return ResponseEntity.ok(rec);
		}

		try {
			return ResponseEntity.ok(storyService.getOrCreateStory(result, scenes));
		} catch (AiCaller.AiFail f) {
			// AI가 안 되면 빈 화면 대신 인생 기록으로 엮은 이야기 + 까닭 안내 (원인은 AiCaller 가 콘솔에 한 줄)
			return ResponseEntity.ok(storyService.recordStory(result, f.userMessage, scenes));
		} catch (Exception e) {
			e.printStackTrace(); // DB 저장 등 AI 밖의 문제
			return ResponseEntity.status(500).body("이야기를 불러오지 못했어요. 잠시 후 다시 눌러 주세요.");
		}
	}
}
