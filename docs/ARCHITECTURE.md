# 코드 구조와 파일별 설명

이 문서는 저장소의 모든 파일이 **무슨 역할을 하는지**, **왜 그렇게 나눴는지**를 설명합니다.
면접에서 "이 부분은 어떻게 동작하나요?"라는 질문이 나오면 바로 해당 파일로 갈 수 있게 정리했습니다.

---

## 1. 한눈에 보기

```text
soriot/
├── build.gradle.kts / settings.gradle.kts / gradlew   빌드 설정 (Spring Boot 3.5, Kotlin 2.1, JDK 21)
├── Dockerfile / .dockerignore                         운영 이미지 (멀티 스테이지, non-root)
├── docker-compose.yml                                 로컬에서 app + PostgreSQL 실행
├── deploy/                                            Lightsail 서버용 운영 compose(app + PostgreSQL + Caddy), 백업 스크립트
├── .github/workflows/                                 CI(테스트·벤치마크), CD(이미지 빌드 → Lightsail 배포)
├── src/main/kotlin/com/soriot/
│   ├── domain/        순수 도메인: 옷 모델, 색 조화, 코디 검증·추천, 빈칸 분석   (Spring 의존 없음)
│   ├── agent/         에이전트: 도구 정의, 실행 루프, 가드레일, 프롬프트         (Spring 의존 없음)
│   ├── application/   유스케이스 서비스: 인증, 옷장, 이미지, 채팅, 사용량 제한
│   ├── api/           HTTP 계층: 컨트롤러, 요청 DTO, 에러 → 상태 코드 변환
│   ├── infra/         외부 연동: Gemini, Open-Meteo, SerpAPI
│   ├── persistence/   JPA 엔티티와 리포지토리
│   └── config/        설정 프로퍼티, 인증 인터셉터
├── src/main/resources/
│   ├── application.yml            환경 설정 (모든 비밀값은 환경 변수)
│   ├── db/migration/V1__init.sql  Flyway 스키마
│   └── static/                    웹 UI (index.html, app.js, art.js, style.css)
├── src/test/kotlin/com/soriot/    단위·통합 테스트, 오프라인 벤치마크, 테스트용 가짜 구현
├── evaluation/                    라이브 에이전트 평가 하네스(Python), 시나리오, 결과
└── notebooks/                     초기 아이디어 실험 노트북 (참고용)
```

### 의존 방향

```text
api ──▶ application ──▶ agent ──▶ domain
 │            │            ▲
 │            └──▶ persistence
 └── config        infra ──┘ (agent의 인터페이스를 구현)
```

- **domain**과 **agent**는 Spring·JPA·HTTP를 전혀 모릅니다. 그래서 가짜 LLM만 있으면 에이전트 루프 전체를 빠르게 테스트할 수 있습니다.
- **infra**는 agent가 정의한 인터페이스(`LlmClient`, `WeatherProvider`, `ProductSearch`, `VisionClient`)를 구현합니다. 의존성 역전이라서, Gemini를 다른 LLM으로 바꿔도 agent 코드는 그대로입니다.
- **api**는 입력 검증과 사용자 식별만 하고 바로 application으로 넘깁니다. 비즈니스 로직을 두지 않습니다.

---

## 2. 요청이 처리되는 과정

### 2-1. 채팅 한 턴 (`POST /api/chat`)

1. `AuthInterceptor`가 `Authorization: Bearer <token>`을 사용자 ID로 바꿔 요청 속성에 넣습니다.
2. `ChatController.chat`이 `ChatRequest`를 검증하고 `StylistService.chat`을 호출합니다.
3. `StylistService`가 처리하는 순서는 다음과 같습니다.
   1. 대화 소유권을 확인합니다 (다른 사람 대화면 404).
   2. `UsageLimiter.consume`으로 하루 사용량을 확인하고 1회 차감합니다. 초과했으면 5번 대신 `RuleBasedStylist`가 AI 없이 답합니다.
   3. 이전 대화(최근 6턴)와 옷장을 불러옵니다.
   4. 메시지에서 예산을 추출하고(`Budget`) `AgentContext`를 만듭니다.
   5. `ModelRouter`로 경로(가벼운 모델 / 기본 모델)를 정하고 `StylistAgent.run`을 실행합니다. 이 동안에는 DB 트랜잭션을 잡지 않습니다. 모든 공급자가 실패하면(`ProviderUnavailableException`) `RuleBasedStylist`로 대신 답합니다.
   6. 사용자 메시지와 결과 전체(trace 포함)를 `messages` 테이블에 저장합니다.
   7. 지표(지연, 토큰, 도구 호출, 가드레일 수정, AI 없이 답한 횟수 `soriot.agent.degraded`)를 기록합니다.
4. `StylistAgent.run`의 루프는 다음과 같습니다.
   - LLM 호출 → 도구 호출 요청이 오면 `Tools.execute`로 실행 → 결과를 대화에 덧붙여 다시 LLM 호출 → …
   - `final_answer`가 오면 `checkFinalAnswer`(가드레일)로 검증합니다. 실패하면 문제 목록을 돌려주고 다시 시도하게 합니다(최대 2회).
   - 최대 8단계를 넘기면 안전하게 종료합니다.
5. JSON 응답에는 `reply`, `outfits`, `products`, `weather`, `trace`, `metrics`가 들어갑니다.

### 2-2. 사진 자동 태깅

`POST /api/images` (multipart) → `ImageService.upload`가 이미지인지 확인하고 1280px JPEG로 재인코딩해 저장합니다(EXIF 제거).
그다음 `POST /api/images/{id}/autotag` → `StylistService.autotag` → `GeminiClient.tagGarment`가 JSON 스키마를 지정한 구조화 출력으로 `GarmentDraft`를 반환합니다.
사용자가 화면에서 확인·수정한 뒤 `POST /api/closet/items`로 저장합니다. AI는 제안만 하고, 저장은 사람이 결정합니다.

---

## 3. 파일별 설명

### 3-1. `domain/`: 순수 도메인 로직

| 파일 | 역할 |
|---|---|
| `Models.kt` | 핵심 데이터. `Garment`(옷), `Category`·`Season` 열거형, `GarmentDraft`(AI가 제안한 속성), `RecommendRequest`(추천 조건). `Garment.brief()`는 LLM에 넘길 요약본(작은 프롬프트, 명시적 ID)을 만들고, `swatch`는 사진이 없을 때 쓸 대표 색입니다. |
| `Colors.kt` | 한국어 색 이름을 색 계열로 정규화합니다("연청"→denim, "카멜"→beige). `harmony()`는 뉴트럴/포인트 컬러 개수, 충돌 조합, 형광색, 톤온톤, 패턴 중복을 보고 0~100점과 **사람이 읽을 수 있는 이유**를 돌려줍니다. 학습 모델이 아니라 설명 가능한 규칙이라, 에이전트가 근거로 인용할 수 있습니다. |
| `Styling.kt` | 프로젝트의 핵심 엔진입니다. `validateOutfit`은 가드레일이 쓰는 검증기로, 없는 ID, 상의+하의/원피스 구성, 원피스+하의 금지, 개수 제한은 **오류**로, 색 조화·계절·기온(12°C 미만 아우터 필요, 24°C 이상 아우터 과함)·격식 차이는 **경고와 감점**으로 처리합니다. `recommendOutfits`는 후보를 생성하고(카테고리당 30개로 조합 폭발 방지) 검증·점수화한 뒤, 같은 상의·하의가 결과에 2번까지만 나오게 해서 다양성을 지킵니다. `closetGaps`는 기본 아이템 11종을 가상으로 추가해 늘어나는 완성 코디 수를 셉니다. `pairings`는 옷 하나와 잘 어울리는 보유 아이템과 완성 코디를 찾습니다. |
| `Baseline.kt` | 첫 MVP의 추천 방식(상의×하의 조합을 태그·ID 순으로 정렬)을 **일부러 남겨 둔** 파일입니다. 벤치마크와 LLM 심사의 비교 기준입니다. |
| `Budget.kt` | "5만원 이하", "49,000원 미만", "2.5만 원 이내"에서 가격 상한을 추출합니다. "5만원대"처럼 범위를 뜻하는 표현은 상한으로 보지 않습니다. |
| `Weather.kt` | `WeatherInfo` 모델과 날씨 코드 → 한국어, 기온 → 레이어링 조언 규칙(일교차, 비 소식 포함)입니다. |
| `Preferences.kt` | 개인화. `UserProfile`(성별·선호 스타일·피하는 색·메모)과 좋아요/별로예요 기록으로 `Preferences`를 만듭니다. `adjust()`는 후보 코디 점수를 조정하고(피하는 색 감점, 좋아한 아이템 가산, 별로예요 조합 대폭 감점) 그 이유를 돌려줍니다. 같은 파일의 `ItemResolver`는 사용자 문장("레드 체크 스커트를")을 옷장 아이템과 연결합니다. 조사가 붙어도 앞부분이 일치하면 같은 단어로 보고, 색 이름 하나만으로는 연결하지 않습니다. |
| `DemoCloset.kt` | 14벌짜리 샘플 옷장입니다. 데모와 테스트·평가의 기준 데이터로 쓰고, 검증기가 잡아내는지 보여 주려고 일부러 네온 그린 상의 같은 함정 아이템을 넣었습니다. |

### 3-2. `agent/`: AI 에이전트

| 파일 | 역할 |
|---|---|
| `Contracts.kt` | 에이전트와 바깥 세계 사이의 **포트(인터페이스)**입니다. `LlmClient`, `VisionClient`, `WeatherProvider`, `ProductSearch`, 그리고 `Message`·`ToolCall`·`ToolResult`·`LlmTurn`·`Usage` 같은 공급자 중립 데이터 구조입니다. `Message.raw`는 Gemini가 준 원본 content(thought signature 포함)를 그대로 보관했다가 다음 턴에 다시 보내는 용도입니다. |
| `Tools.kt` | 에이전트가 쓸 수 있는 도구 9종과 `final_answer`. 도구마다 **JSON Schema 명세**(LLM이 보는 것)와 **핸들러**(실제 실행)가 짝을 이룹니다. 핸들러는 모델을 믿지 않습니다. ID는 옷장에서 확인하고, 상품 검색 가격은 `min(모델이 넣은 값, 사용자가 말한 예산)`으로 자르고, 상품 검색은 요청당 3회로 제한합니다. 잘못된 인자나 외부 장애는 예외를 던지지 않고 `{"error": ...}`로 돌려줘서 모델이 스스로 회복하게 합니다. `AgentContext`는 한 요청 동안 공유하는 상태(옷장, 조회한 날씨, 검색된 상품)이고, `Args`는 숫자가 Int·Long·Double 중 무엇으로 와도 받아 주는 인자 접근기입니다. |
| `StylistAgent.kt` | **에이전트 루프**입니다. 생각 → 도구 호출 → 관찰을 반복하다가 `final_answer`에서 `checkFinalAnswer`로 두 단계 검증을 합니다. 하드 문제(없는 ID, 불가능한 조합, 가짜·예산 초과 상품)는 최대 2번 수정하게 합니다. 품질 문제(날씨 불일치, 색 충돌, 언급한 옷 누락, 피하는 색, 별로예요 조합, 중복)는 한 번 개선 의견을 주고, 모델이 이유를 대면 유지를 허용합니다. 모든 단계를 `trace`로, 지연·토큰·도구 호출·수정 횟수를 `metrics`로 남깁니다. `historyMessages`는 이전 대화를 복원할 때 전에 추천한 코디의 ID를 함께 붙여서 "그 셔츠"가 무엇인지 알 수 있게 합니다. |
| `Routing.kt` | **모델 라우팅과 장애 전환.** `ModelRouter`는 인사·주제 밖 질문을 가벼운 모델(`GEMINI_LIGHT_MODEL`)로, 옷·날씨·일정·구매 관련 질문을 기본 모델로 보냅니다. `FailoverLlmClient`는 1순위 공급자가 실패하면 2순위로 넘기고, 일정 시간(기본 60초) 동안 1순위를 건너뜁니다(서킷 브레이커). |
| `RuleBasedStylist.kt` | **AI 없이 답하는 모드.** 하루 AI 한도를 다 썼거나 모든 공급자가 실패하면, 메시지에서 도시·날짜(오늘/내일/모레/주말)·상황(출근·데이트·하객 등)·언급한 옷을 뽑아 같은 규칙 엔진으로 코디를 골라 답합니다. 옷과 무관한 질문에는 날씨를 알려 주고 일정을 묻습니다. 에러 화면 대신 쓸 수 있는 답이 나갑니다. |
| `Prompts.kt` | 시스템 프롬프트(`stylist-agent-v3`). 컨텍스트로 오늘 날짜·계절, 사용자 취향, 옷장 목록(80벌 이하일 때 `ID | 이름 | 종류 | 색 | 계절 | 격식 | 태그` 한 줄씩), 이번 메시지에서 언급된 옷의 ID를 넣습니다. 지시로는 도구 사용 원칙 8가지, TPO→격식 기준표, 도구 흐름 예시 5개(few-shot), 답변 형식, **대화 범위 규칙**(옷과 무관한 질문은 한두 문장으로 짧게 답하거나 정중히 거절한 뒤 날씨·계절 이야기로 돌려 오늘 일정을 묻기. 가사·책 본문 같은 저작물, 의료·법률·투자 조언, 정치적 의견, 코드 작성은 거절)을 담았습니다. 답변에 이모지를 쓰지 않도록 했습니다. 버전은 trace·로그·평가 리포트에 남습니다. |
| `MiniJson.kt` | trace 미리보기용 초소형 JSON 직렬화기입니다. agent 패키지가 Jackson에 의존하지 않게 하려고 만들었습니다. |

### 3-3. `application/`: 유스케이스

| 파일 | 역할 |
|---|---|
| `AuthService.kt` | 회원가입·로그인·로그아웃·토큰 검증. 비밀번호는 BCrypt로 해시합니다. 토큰은 256비트 난수이고 DB에는 SHA-256 해시만 저장해서, DB가 유출돼도 세션은 유출되지 않습니다. 없는 아이디로 로그인할 때도 BCrypt 비교를 한 번 수행해 응답 시간으로 계정 존재 여부를 알 수 없게 했습니다. 만료 토큰은 1시간마다 정리합니다. |
| `ClosetService.kt` | 옷 CRUD와 데모 옷장 불러오기. 공백 제거·중복 제거 같은 입력 정리를 하고, 붙이려는 사진이 **본인 것인지** 확인합니다. |
| `ImageService.kt` | 업로드 검증(5MB, 2,500만 화소), 실제로 이미지인지 확인(ImageIO), 1280px JPEG 재인코딩(EXIF 제거, 투명 배경은 흰색). |
| `StylistService.kt` | 채팅 유스케이스(2-1 참고), 자동 태깅, 대화 목록·기록. Micrometer로 `soriot.agent.latency`, `soriot.agent.tokens`, `soriot.agent.tool.calls{tool,ok}`, `soriot.agent.guardrail.repairs`를 기록하고, 턴마다 한 줄 구조화 로그를 남깁니다. |
| `ProfileService.kt` | 프로필 조회·수정, 좋아요/별로예요 피드백 저장(본인 옷만 허용), 최근 피드백 50개로 `Preferences`를 계산해 에이전트와 규칙 추천에 넘깁니다. |
| `UsageLimiter.kt` | 1인당·전체 하루 AI 호출 상한. DB에 저장해서 재시작·재배포 후에도 유지됩니다(한국 시간 기준 날짜). |
| `Errors.kt` | 애플리케이션 예외들. HTTP 상태 코드로 바꾸는 일은 `api/ErrorHandler`가 한곳에서 합니다. |

### 3-4. `api/`: HTTP 계층

| 파일 | 역할 |
|---|---|
| `Controllers.kt` | 모든 REST 엔드포인트. 각 메서드는 입력 검증 → 사용자 ID 확인 → 서비스 호출만 합니다. 아래 엔드포인트 표를 참고하세요. |
| `Dtos.kt` | 요청 DTO와 Bean Validation 규칙(아이디 형식, 비밀번호 길이, 격식 1~5, 리스트 길이 등). |
| `ErrorHandler.kt` | 예외를 `{"detail": "..."}` 형식과 상태 코드로 바꿉니다: 404, 409, 401, 422(검증), 429(사용량), 503(외부 AI 장애). |

| 메서드 | 경로 | 설명 | 인증 |
|---|---|---|---|
| GET | `/api/health` | 상태, 모델, AI·상품 검색 사용 가능 여부 | - |
| POST | `/api/auth/register`, `/api/auth/login` | 토큰 발급 | - |
| POST | `/api/auth/logout` | 토큰 폐기 | 필요 |
| GET/POST/PUT/DELETE | `/api/closet`, `/api/closet/items/{id}` | 옷장 CRUD | 필요 |
| POST | `/api/closet/demo` | 데모 옷장 14벌 | 필요 |
| GET | `/api/closet/gaps` | 빈칸 분석 (LLM 없음) | 필요 |
| GET | `/api/closet/items/{id}/pairings` | 어울리는 옷 (LLM 없음) | 필요 |
| POST | `/api/recommend` | 규칙 기반 코디 (LLM 없음) | 필요 |
| GET | `/api/weather` | 일기예보 | 필요 |
| POST | `/api/images` | 사진 업로드 (multipart) | 필요 |
| GET | `/api/images/{id}` | 사진 조회 (본인만) | 필요 |
| POST | `/api/images/{id}/autotag` | 사진 → 속성 제안 (Gemini Vision) | 필요 |
| GET/POST | `/api/conversations` | 대화 목록·생성 | 필요 |
| GET | `/api/conversations/{id}/messages` | 대화 기록 (trace 포함) | 필요 |
| POST | `/api/chat` | **에이전트 실행** | 필요 |
| GET | `/api/me/usage` | 오늘 AI 사용량 | 필요 |
| GET/PUT | `/api/me/profile` | 내 취향 (성별·선호 스타일·피하는 색·메모) | 필요 |
| POST | `/api/feedback` | 코디 좋아요(+1) / 별로예요(-1) | 필요 |

### 3-5. `infra/`: 외부 연동

| 파일 | 역할 |
|---|---|
| `GeminiClient.kt` | Gemini REST API를 직접 호출합니다(SDK 없음). 도구 명세를 `functionDeclarations`(`parametersJsonSchema`)로 보내고, 응답의 `functionCall`을 `ToolCall`로 바꿉니다. 모델 content는 원본 그대로 보관했다가 다음 턴에 다시 보냅니다(멀티 스텝 도구 호출에 필요). thought 파트는 사용자 응답에서 뺍니다. 자동 태깅은 `responseJsonSchema`로 구조화 출력을 강제합니다. 재시도 정책: 429는 4초·8초, 5xx·타임아웃은 1.5초·3초 간격으로 최대 2회 재시도하고, 400·401·403·404는 즉시 실패시켜 원인별 한국어 메시지로 바꿉니다. 읽기 타임아웃은 60초입니다. |
| `OpenAiCompatibleClient.kt` | 2순위 공급자. Chat Completions 형식(`/chat/completions`, function tools)을 쓰므로 `OPENAI_BASE_URL`만 바꾸면 같은 형식을 지원하는 다른 공급자나 로컬 서버에도 연결됩니다. Gemini 원본 content 없이 텍스트와 도구 호출만으로 메시지를 다시 만들기 때문에, Gemini로 시작한 대화를 중간에 이어받을 수 있습니다. |
| `OpenMeteoClient.kt` | Open-Meteo 일기예보(키 불필요). 주요 국내 도시는 좌표를 내장해 지오코딩 호출을 줄였습니다. |
| `SerpApiShopping.kt` | 구글 쇼핑 검색. https 링크만 통과시키고 중복을 제거합니다. 예산이 있으면 원화로 확인되지 않는 상품($ 표기 등)이나 가격을 모르는 상품은 뺍니다. |
| `AiConfig.kt` | 위 구현체를 스프링 빈으로 등록합니다. 채팅 모델은 Gemini(기본 → 보조 모델) → OpenAI 호환 공급자(설정 시) 순서로 묶고, 가벼운 모델 경로는 실패 시 이 묶음으로 넘어갑니다. 사진 태깅은 Gemini만 씁니다. 상품 검색은 `SERPAPI_KEY`가 있을 때만 켭니다. 테스트에서는 `@Primary` 가짜 빈이 이들을 대체합니다. |

### 3-6. `persistence/`, `config/`, 리소스

| 파일 | 역할 |
|---|---|
| `persistence/Entities.kt` | JPA 엔티티: `users`, `auth_tokens`, `images`, `garments`, `conversations`, `messages`, `ai_usage`. 색·태그·계절 같은 작은 배열은 `StringListConverter`로 JSON 문자열 한 칸에 저장해 H2와 PostgreSQL 양쪽에서 똑같이 동작합니다. `GarmentEntity.toDomain()`이 도메인 모델로 바꿉니다. |
| `persistence/Repositories.kt` | Spring Data JPA 리포지토리. 조회 메서드에 항상 `userId`를 함께 걸어 **다른 사용자의 데이터에 접근할 수 없게** 했습니다(`findByIdAndUserId`). |
| `config/AppConfig.kt` | `SoriotProperties`(타입 안전 설정: 모델, 타임아웃, 하루 상한, 토큰 유효기간), `WebConfig`(인터셉터 등록), `AuthInterceptor`(Bearer 토큰 → `userId` 요청 속성, 실패 시 401 JSON). |
| `SoriotApplication.kt` | 진입점. |
| `resources/application.yml` | 모든 비밀값은 `${ENV:기본값}` 형태입니다. 로컬은 H2 파일 DB(PostgreSQL 모드), 운영은 `DATABASE_URL`로 PostgreSQL을 씁니다. 로컬 `.env`를 자동으로 읽고, 가상 스레드와 graceful shutdown을 켰습니다. |
| `resources/db/migration/V2__personalization.sql` | `user_profiles`, `outfit_feedback` 테이블 추가. 운영 DB에 이미 V1이 적용돼 있어도 배포하면 Flyway가 V2만 이어서 실행합니다. |
| `resources/db/migration/V1__init.sql` | Flyway 스키마. 운영(PostgreSQL)과 로컬·테스트(H2)에서 모두 실행되도록 이식 가능한 SQL만 썼습니다. 스키마는 Flyway가 소유하고 Hibernate는 생성하지 않습니다(`ddl-auto: none`). |
| `resources/static/` | 프레임워크 없는 웹 UI. `app.js`가 REST API만 호출합니다. 채팅(코디 카드, 상품, 추론 과정 펼치기), 옷장(사진 업로드 → 자동 태깅 → 확인 저장, 수정·삭제), 분석(날씨 반영 빠른 코디, 빈칸 분석, 어울리는 옷) 화면이 있습니다. 모든 출력은 이스케이프해서 XSS를 막았습니다. 사진이 없는 옷은 `art.js`가 종류(티셔츠·니트·후드·셔츠·바지·반바지·스커트·원피스·코트·재킷·패딩·스니커즈·구두·가방·모자)에 맞는 SVG 일러스트를 옷 색상으로 칠하고 체크·스트라이프 패턴까지 그려서 보여 줍니다. 디자인은 무채색 바탕에 남색 포인트 하나, Pretendard 글꼴, 이모지 없는 문구를 기준으로 했습니다. Spring이 함께 서빙하므로 **배포 단위는 하나**입니다. |

### 3-7. 테스트 (`src/test/kotlin`)

| 파일 | 무엇을 검증하나 |
|---|---|
| `domain/StylingTest.kt` | 색 정규화, 색 충돌 감지, 없는 ID·불가능한 구성 거부, 기온·격식 경고, 추천 결과가 항상 검증을 통과하는지, 추운 날 아우터 포함, 고정 아이템 유지, baseline이 1순위로 고르는 충돌 조합을 rules-v2는 피하는지, 빈칸 분석, 예산 추출, 날씨 조언. |
| `agent/StylistAgentTest.kt` | 각본대로 응답하는 가짜 LLM으로 검증: 날씨 → 후보 생성 → 답변 흐름과 기온 전달, **없는 ID를 거절하고 모델이 고치는 과정**, 수정 한도를 넘기면 제안 제외, 모델이 예산을 무시해도 코드가 강제하는지, 존재하지 않는 상품 ID 거부, 도구 오류가 대화를 깨뜨리지 않는지, 상품 검색 횟수 제한, 단계 상한, 대화 기록에 이전 코디 ID 유지. |
| `api/ApiIntegrationTest.kt` | 실제 스프링 컨텍스트 + H2 + MockMvc로 검증: 인증 필수·로그아웃, 데모 옷장·빈칸 분석·규칙 코디, **사용자 간 데이터 격리**, 채팅 → trace 저장 → 다음 턴에 이전 ID 전달, 하루 한도 초과 시 429, 사진 비공개·자동 태깅·남의 사진 연결 차단·비이미지 거부, 입력 검증 422. |
| `domain/PersonalizationTest.kt` | 문장 → 옷 연결(조사·부정·없는 옷·색 단독), 피드백 → 선호도 계산, 피하는 색 제외, 별로예요 조합이 다시 1위가 되지 않는지, 좋아한 아이템 가산. |
| `agent/RoutingTest.kt` | 질문별 모델 경로, 장애 전환과 쿨다운, AI 없이 답하는 모드(유효한 코디, 언급한 옷 유지, 주제 밖 질문 처리, 날씨 서비스 장애), 날짜 단어와 조사 처리. |
| `agent/StylistAgentTest.kt` 안 `QualityGateTest` | 날씨 불일치 → 품질 점검 → 수정 수용, 이유를 대면 원래 선택 유지, 언급한 옷 누락 감지와 ID 전달, 프롬프트에 옷장·계절·취향이 들어가는지, 성별이 검색어에 붙는지, 피하는 색 감지. |
| `bench/OfflineBenchmark.kt` | 합성 옷장 200개 × 시나리오 4개 벤치마크(`./gradlew benchmark`). |
| `support/Fakes.kt` | `ScriptedLlm`(각본 LLM), `FakeWeather`, `FakeShopping`, `FakeVision`. 테스트가 네트워크나 API 비용 없이 결정적으로 돌게 합니다. |

### 3-8. 배포·평가 파일

| 파일 | 역할 |
|---|---|
| `Dockerfile` | 1단계는 JDK 이미지에서 bootJar를 빌드하고(의존성 레이어 캐시), 2단계는 JRE 이미지에 jar만 복사해 non-root 사용자로 실행합니다. 메모리는 컨테이너 한도의 75%, 헬스 체크는 `/actuator/health`입니다. |
| `docker-compose.yml` | 로컬에서 운영과 같은 PostgreSQL 16으로 실행합니다. |
| `deploy/docker-compose.prod.yml` | Lightsail 서버용. 앱 + PostgreSQL 16(외부 비공개) + Caddy(Let's Encrypt 자동 HTTPS). 2GB 서버에 맞춰 앱 메모리는 900MB로 제한하고, PostgreSQL 설정도 작게 잡았습니다. 로그는 크기 제한 회전을 씁니다. 두 번째 프로젝트용 자리를 주석으로 남겨 두었습니다. |
| `deploy/backup.sh` | 매일 `pg_dump`로 DB를 백업하고 최근 7개를 보관합니다(cron 등록). |
| `deploy/Caddyfile` | HTTPS 종료, gzip, 리버스 프록시. 운영 지표 엔드포인트(`/actuator/metrics`)는 외부에 공개하지 않습니다. |
| `.github/workflows/ci.yml` | PR과 main 푸시마다 테스트와 오프라인 벤치마크를 실행하고 테스트 리포트를 보관합니다. |
| `.github/workflows/deploy.yml` | CI가 통과하면 이미지를 빌드해 GHCR에 푸시하고, SSH로 Lightsail 서버에 접속해 compose로 새 이미지를 띄운 뒤 헬스 체크가 통과할 때까지 기다립니다. 실패하면 로그를 출력하고 실패 처리합니다. |
| `evaluation/run.py` | 라이브 평가 하네스 v2. 케이스마다 새 사용자를 만들고, 프로필·피드백을 적용하고, 멀티턴 대화를 보냅니다. 반복 실행(`--repeat`), 범주별 점수, 루브릭 심사(1~5점 4항목)와 첫 MVP 대비 승률을 계산합니다. |
| `evaluation/agent_cases.json` | 10개 범주 39개 시나리오와 기대 조건. `offtopic` 범주 6개(로또, 코드, 가사, 정치, 인사, 상식)는 짧은 답(220자 이하), 질문으로 끝맺기, 금지 문구 없음, 도구 호출 1회 이하를 확인합니다. |
| `evaluation/compare.py` | 두 리포트(예: v1 vs v2)의 지표 변화, 개선·악화된 케이스를 표로 비교합니다. |
