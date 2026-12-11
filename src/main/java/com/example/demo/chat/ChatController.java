package com.example.demo.chat;

import java.util.List;
import java.util.Map;

import org.springframework.context.event.EventListener;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.simp.annotation.SendToUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

@RestController
@RequestMapping("/api/chat")
public class ChatController {
	
	private ChatService service;
	// 서버가 여러 대여도 같은 나라 사람 모두에게 가도록 Redis 를 거쳐 방송 (ChatBroadcaster)
	// ※ 나에게만 가는 오류 안내(@SendToUser)는 내 연결이 있는 이 서버에서 바로 보냄
	private ChatBroadcaster broadcaster;
	
	public ChatController(ChatService service, ChatBroadcaster broadcaster) {
		this.service = service;
		this.broadcaster = broadcaster;
	}
	
	@MessageMapping("/chat/{countryCode}")
	@SendToUser("/queue/chatError")
	public Map<String,String> send(@DestinationVariable String countryCode, @Header("simpSessionId") String sessionId, ChatDTO dto) {
		if (countryCode == null || countryCode.length() != 3) {
			return Map.of("message", "나라를 찾지 못했어요.");
		}
		// 비회원으로 들어왔다가 로그인했으면 먼저 회원으로 바꾸고, 영향받은 나라의 명단도 새로 보냄
		for (String code : service.upgradeGuest(sessionId, countryCode, dto.getToken())) {
			sendPlayers(code);
		}
		String error = service.send(sessionId, countryCode, dto);
		if(error != null) {
			return Map.of("message", error);
		}
		broadcaster.send("/topic/chat/" + countryCode, dto);
		return null;
	}
	
	// 지금 그 나라에서 살고 있는 회원·비회원만 접속자 명단 조회 가능 (ChatSubscribeGuard 와 같은 기준)
	@GetMapping("/{countryCode}/players")
	public ResponseEntity<List<ChatPlayerDTO>> players(@PathVariable String countryCode,
			@RequestParam(required = false) String guestToken,
			@RequestHeader(value = "Authorization", required = false) String auth) {
		String token = (auth != null && auth.startsWith("Bearer ")) ? auth.substring(7) : null;
		if (!service.canListen(countryCode, token, guestToken)) {
			return ResponseEntity.status(403).build();
		}
		return ResponseEntity.ok(service.players(countryCode));
	}

	@MessageMapping("/chat/{countryCode}/join")
	public void join(@DestinationVariable String countryCode, @Header("simpSessionId") String sessionId, ChatPlayerDTO dto) {
		if (countryCode.length() != 3) return;
		for (String code : service.join(sessionId, countryCode, dto)) {
			sendPlayers(code);
		}
	}

	@MessageMapping("/chat/{countryCode}/move")
	public void move(@DestinationVariable String countryCode, @Header("simpSessionId") String sessionId, ChatPlayerDTO dto) {
		ChatService.MoveResult res = service.move(sessionId, countryCode, dto);
		if (res != null) {
			if (res.isPlaceChanged()) {
				// 다른 장소로 이동하면 이전 장소의 대기자가 즉시 당겨지고 새 장소 순번도 반영되도록 명단 브로드캐스트
				sendPlayers(countryCode);
			} else {
				broadcaster.send("/topic/chat/" + countryCode + "/move", res.getPlayer());
			}
		}
	}

	// 인게임 나가기·화면 이동·로그아웃·브라우저 종료 시 캐릭터 즉시 접속 해제 (STOMP)
	@MessageMapping("/chat/{countryCode}/leave")
	public void leaveRoom(@Header("simpSessionId") String sessionId) {
		String countryCode = service.leave(sessionId);
		if (countryCode != null) {
			sendPlayers(countryCode);
		}
	}

	// 브라우저 닫기·새로고침·로그아웃 시 sendBeacon 으로 캐릭터 즉시 접속 해제 (HTTP)
	@PostMapping("/{countryCode}/leave")
	public void leaveBeacon(@PathVariable String countryCode, @RequestBody(required = false) ChatPlayerDTO dto) {
		if (dto == null || dto.getClientId() == null || dto.getClientId().isEmpty()) return;
		for (String code : service.leaveByClientId(dto.getClientId())) {
			sendPlayers(code);
		}
	}

	@EventListener
	public void leave(SessionDisconnectEvent event) {
		String countryCode = service.leave(event.getSessionId());
		if (countryCode != null) {
			sendPlayers(countryCode);
		}
	}

	private void sendPlayers(String countryCode) {
		broadcaster.send("/topic/chat/" + countryCode + "/players", service.players(countryCode));
	}
}
