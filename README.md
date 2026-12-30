# 환승인생 v3 — 로그인 토큰 · 채팅 고도화 (개인)

팀 프로젝트 [환승인생](https://github.com/msjbkim03-svg/lifeproject-backend)에서 한계였던 **로그인 토큰 관리**와 **채팅 접속자 명단**을 혼자 다시 설계한 서버입니다. 이후 팀원들의 고도화와 합쳐 [www.nextlife.now](https://www.nextlife.now)에 배포했습니다. 환승인생은 게임 '80억분의 1'에서 영감을 받아 만든 팀 프로젝트입니다.

> **커밋 작성자 안내** — 팀 코드(2026.12.03까지)에 제 작업 커밋 `c614654`(2026.12.11)를 더한 저장소입니다. 이 저장소의 `김민승` 커밋은 2차 저장소의 `재영` 커밋과 같은 작업입니다.

## 무엇이 달라졌나

| | 이전 (팀 프로젝트) | v3 |
|---|---|---|
| 로그인 토큰 | JWT 1개 (3시간) | Access 30분 + Refresh 14일 (HttpOnly 쿠키) |
| 토큰 끊기 | 비밀번호를 바꾸기 전까지 유효 | Redis에서 Refresh 삭제 (Access는 최대 30분) |
| 채팅 접속자 명단 | 서버 메모리 | Redis |
| 서버를 2대로 늘리면 | 서버마다 명단이 다름 | Redis Pub/Sub으로 같이 공유 |

## 토큰 재발급 흐름

```mermaid
sequenceDiagram
    participant B as 브라우저
    participant S as 서버
    participant R as Redis
    B->>S: 로그인
    S->>R: Refresh 토큰의 SHA-256 값만 저장
    S-->>B: Access (30분) + Refresh (HttpOnly 쿠키, 14일)
    Note over B,S: Access 만료
    B->>S: POST /api/auth/refresh
    S->>R: 옛 토큰을 꺼내 지우고 '사용함' 표시
    S->>S: 회원 상태와 비밀번호 버전 확인
    S->>R: 새 토큰 저장
    S-->>B: 새 Access + 새 Refresh (Rotation)
```

## 채팅 구조

```mermaid
flowchart LR
    A["브라우저 A"] <--> S1["서버 1"]
    B["브라우저 B"] <--> S2["서버 2"]
    S1 <--> R[("Redis<br/>접속자 명단 · 도배 제한<br/>Pub/Sub")]
    S2 <--> R
```

## 문제와 해결

| 문제 | 해결 |
|---|---|
| 이미 쓴 Refresh 토큰이 다시 오면 도난일 수 있음 | 회전 10초 뒤에 다시 오면 그 회원의 토큰을 모두 삭제 (10초 안은 동시 요청으로 보고 그 요청만 실패) |
| 비밀번호를 바꿔도 다른 기기의 로그인이 남음 | 재발급할 때 비밀번호 버전을 확인하고, 다르면 모든 Refresh 토큰 삭제 |
| `GETDEL` 명령은 Redis 6.2부터라 옛 버전에서 실패 | Lua 스크립트로 '읽고 지우기'를 한 번에 처리 |
| 서버가 갑자기 꺼지면 그 서버의 접속자가 명단에 남음 | 서버별 생존 신호(heartbeat)를 두고, 꺼진 서버의 접속자는 정리 |

## 테스트

JUnit 테스트 32개를 작성했습니다. 로그인 · 재발급 · 로그아웃, Refresh 토큰 회전과 재사용 감지, Redis 채팅 명단과 방송을 확인합니다.

```bash
./mvnw test
```

Redis 테스트는 `localhost:6379`의 Redis가 필요하고, 꺼져 있으면 건너뜁니다.

## 실행 방법

- 준비: Java 21, Oracle, Redis
- `src/main/resources/application-secret.properties` (저장소에 없음)에 아래 값을 넣습니다.
  `DB_PASSWORD`, `JWT_SECRET`, `GEMINI_API_KEY`, `google.client.id`, `recaptcha.secret`, `spring.mail.username`, `spring.mail.password`
- DB와 Redis 주소는 `application.properties`에서 설정합니다.
- `./mvnw spring-boot:run`
