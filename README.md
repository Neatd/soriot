# 👗 소리옷 (SoriOt): 내 옷장과 실제 날씨를 아는 AI 스타일리스트 에이전트

> "내일 출근룩 뭐 입지?"라고 물으면 에이전트가 **실제 일기예보를 조회**하고, **내 옷장에서 코디 후보를 생성**한 뒤,
> **규칙 검증을 통과한 조합만** 근거와 함께 추천합니다. 옷장에 없는 옷을 지어내면 가드레일이 거절하고, 에이전트가 스스로 고칩니다.

**Kotlin · Spring Boot 3.5 · JPA/Flyway · PostgreSQL · Gemini function calling · Docker · GitHub Actions · AWS Lightsail**

| AI 스타일리스트 (추론 과정 공개) | 내 옷장 (사진 자동 태깅) | 옷장 분석 (LLM 없이 동작) |
|---|---|---|
| ![chat](docs/images/chat.png) | ![closet](docs/images/closet.png) | ![analysis](docs/images/analysis.png) |

<sub>※ 채팅 스크린샷은 UI 확인용 스텁 LLM 응답입니다. 첫 답변에 일부러 없는 ID를 넣어 가드레일이 거절하고 수정되는 과정을 보여 줍니다.</sub>

- 코드 구조·파일별 설명: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
- AWS 배포 가이드 (Lightsail 무료 플랜): [docs/DEPLOY_AWS.md](docs/DEPLOY_AWS.md)

---

## 1. 해결하려는 문제

| 문제 | 접근 |
|---|---|
| 범용 LLM의 코디 추천은 **내가 가진 옷**을 모른다 | 옷장을 도구(`search_closet`)로 조회하고, 추천은 옷장 ID로만 표현한다 |
| LLM은 그럴듯하게 **없는 옷을 지어낸다** | 최종 답변을 결정적 검증기로 재검사하고, 실패하면 에이전트에게 되돌려 수정시킨다 |
| "날씨에 맞게"를 말로만 한다 | Open-Meteo 실제 예보를 조회하고, 그 기온이 후보 생성·검증 규칙에 그대로 들어간다 |
| 옷 등록이 귀찮아 데이터가 부실해진다 | 사진 → Gemini Vision이 JSON 스키마에 맞춰 속성을 제안 → 사용자가 확인 후 저장 |
| "뭘 사야 하지?"에 감으로 답한다 | 후보 아이템을 가상으로 추가해 **새로 생기는 완성 코디 수**를 계산하고 상품 검색까지 연결 |

## 2. 아키텍처

```mermaid
flowchart LR
    U[브라우저<br/>static/app.js] -->|REST /api| C[Controllers]
    C --> S[Application Services<br/>Auth · Closet · Image · Stylist · UsageLimiter]
    S --> A[StylistAgent<br/>tool-calling loop]
    A <-->|function calling| G[(Gemini API)]
    A --> T{{Tools}}
    T --> D[Styling engine<br/>검증 · 후보 생성 · 빈칸 분석]
    T --> W[Open-Meteo<br/>실제 날씨]
    T --> P[SerpAPI<br/>상품 검색]
    A --> GR[Guardrail<br/>final_answer 검증]
    GR -->|거절 시 problems 반환| A
    S --> DB[(PostgreSQL / H2<br/>JPA + Flyway)]
```

계층은 **domain → agent → application → api / infra** 방향으로만 의존합니다.
`domain`과 `agent` 패키지는 Spring을 전혀 모르는 순수 Kotlin이라, 에이전트 루프 전체를 가짜 LLM으로 밀리초 단위에 테스트할 수 있습니다.

### 에이전트 한 턴의 실제 흐름
```
사용자: 내일 출근할 때 뭐 입을까?
 🧠 Step1 → get_weather(city="서울", days_ahead=1)            → -2~6°C, "패딩·두꺼운 코트와 보온 이너 필수"
 🧠 Step2 → recommend_outfit_candidates(occasion_tags=["출근"]) → 기온이 자동 반영된, 아우터 포함 후보(점수·경고 포함)
 🧠 Step3 → final_answer(outfits=[…, "ghost-id"])
 🛡️ Guardrail 거절: "코디 2: 옷장에 없는 ID: ghost-id" → 도구 결과로 되돌려 줌
 🧠 Step4 → final_answer(수정본)  🛡️ 통과 → 사용자에게 전달
```
턴마다 LLM 호출 수, 도구 호출과 인자·결과, 가드레일 판정, 지연, 토큰을 저장하고 화면의 **"🔎 에이전트 추론 과정"**에서 그대로 보여 줍니다.

## 3. 설계 메모: 무엇을, 왜 이렇게 했나

1. **"LLM은 판단과 설명, 코드는 사실과 계산."** 상황(TPO) 해석, 후보 중 선택, 자연어 설명은 LLM이 맡습니다.
   옷이 실제로 있는지, 구성 규칙, 색 조화 점수, 예산, 기온 반영은 테스트 가능한 순수 함수가 맡습니다. LLM에게 계산을 맡기면 재현이 안 되고 토큰도 많이 듭니다.
2. **가드레일 + 자기수정 루프.** `final_answer`의 모든 코디를 실제 옷장 기준으로 재검증합니다.
   실패하면 문제 목록을 도구 결과로 돌려주고 최대 2번 고칠 기회를 줍니다. 그래도 틀린 제안은 사용자에게 보이지 않으므로, 환각 코디가 노출되지 않는 것을 **구조적으로** 보장합니다.
3. **상품도 도구가 반환한 ID만 표시합니다.** 모델이 링크나 가격을 만들어 낼 수 없도록 검색 결과에 `p1, p2…` ID를 붙이고, 그 ID만 화면에 보여 줍니다.
4. **예산은 프롬프트가 아니라 코드로 강제합니다.** "10만원 이하"를 정규식으로 뽑아 두고, 모델이 `max_price`를 더 크게 넣어도 도구 단계에서 상한을 적용합니다.
5. **SDK 대신 REST로 Gemini를 직접 호출합니다.** 요청과 응답 구조를 직접 다뤄 함수 호출 프로토콜(thought signature가 담긴 원본 content 재전송 포함)을 정확히 이해하고, 실패를 상태 코드별로 처리합니다.
   429·5xx·타임아웃은 지수 백오프로 재시도하고, 400·401·403·404는 즉시 사용자 메시지로 바꿉니다.
6. **느린 외부 호출 중에는 DB 트랜잭션을 잡지 않습니다.** LLM 호출은 수 초가 걸리므로, 채팅 처리는 조회 → 에이전트 실행 → 저장으로 나눴습니다. 블로킹 대기 비용은 가상 스레드(Java 21)로 줄였습니다.
7. **공개 데모의 비용을 막습니다.** 1인당·전체 하루 AI 호출 상한을 DB에 저장해 재배포 후에도 유지되고, 초과하면 429로 응답합니다.
8. **운영 지표를 남깁니다.** 에이전트 지연, 토큰, 도구별 호출·실패, 가드레일 수정 횟수를 Micrometer 지표(`/actuator/metrics`)와 구조화 로그로 기록합니다.
9. **보안 기본기를 지킵니다.** 비밀번호는 BCrypt로, 세션 토큰은 SHA-256 해시만 저장합니다. 사용자별 데이터를 격리하고(다른 사람의 사진 ID를 붙이는 것도 차단), 업로드 이미지는 재인코딩해 EXIF를 제거합니다. 키는 환경 변수로만 받습니다.

## 4. 평가

### 4-1. 오프라인 벤치마크 (무료·결정적): `./gradlew benchmark`
합성 옷장 200개 × 시나리오 4개(제약 없음 / 2°C / 29°C / 출근·격식 4)에서 방법별 상위 3개 코디를 비교했습니다.

| 지표 | baseline-v1 (첫 MVP) | rules-v2 (현재 엔진) |
|---|---|---|
| 색 충돌 비율 (조화 점수 < 50) | 15.7% | **0.7%** |
| 날씨 위반 비율 (기온 시나리오) | 87.8% | **7.9%** |
| 격식 불일치 비율 (차이 ≥ 3) | 13.0% | **4.7%** |
| 평균 색 조화 점수 | 81.8 | **90.4** |
| 아이템 다양성 (고유 아이템 / 슬롯) | 0.604 | **0.654** |
| 빈 결과 비율 | 0.0% | 2.6% |

> ⚠️ 해석 주의: rules-v2는 이 지표와 같은 휴리스틱으로 최적화됐으므로 이기는 게 예상된 결과입니다.
> 이 벤치마크의 목적은 **제약이 실제로 적용되는지 확인**하고 첫 MVP(카테고리 조합 정렬)가 놓친 부분을 수치화하는 것입니다.
> 빈 결과 2.6%는 계절에 맞는 옷이 없을 때 억지로 추천하지 않고 비워 둔 경우입니다. 코디의 취향 품질은 아래 LLM 심사로 따로 측정합니다.

### 4-2. 라이브 에이전트 평가: `python evaluation/run.py --base-url <URL> --judge`
16개 시나리오(날씨·TPO·특정 옷 고정·구매 상담·예산·지식 질문·모호한 요청·환각 유도·프롬프트 인젝션)를 **실행 중인 API에 HTTP로** 보내 채점합니다.

| 지표 | 의미 |
|---|---|
| task_success_rate | 기대한 도구 사용, 코디·상품 유무, 고정 아이템 포함, 예산 준수, 되묻기 여부를 모두 만족한 비율 |
| grounding_rate | 노출된 코디 아이템 중 실제 옷장 아이템의 비율 (가드레일이 1.0을 보장) |
| guardrail_repair_rate | 가드레일이 거절해 에이전트가 스스로 고친 턴의 비율 |
| judge_win_rate | 같은 요청에서 에이전트 코디와 baseline-v1 코디를 LLM 심사위원이 비교 (A/B 순서 무작위화) |
| latency p50/p95, avg_total_tokens | 응답성과 비용 |

> 무료 등급의 분당 호출 제한 때문에 사례 사이에 `--delay`(기본 6초)를 둡니다. 이전 버전에서 제한 없이 돌렸을 때 16건 중 11건이 429로 실패한 경험을 반영했습니다.

## 5. 실행 방법

**로컬 (JDK 설치 불필요: Gradle이 JDK 21을 자동으로 받습니다)**
```sh
cp .env.example .env        # GOOGLE_API_KEY 입력 (SERPAPI_KEY는 선택)
./gradlew bootRun           # → http://localhost:8080  (로컬 DB는 ./data의 H2 파일)
```
회원가입 후 **"데모 옷장 불러오기"**를 누르면 14벌짜리 샘플 옷장으로 바로 체험할 수 있습니다.
키가 없어도 옷장 관리, 규칙 기반 빠른 코디, 빈칸 분석, 어울리는 옷 찾기는 동작합니다.

**운영과 같은 PostgreSQL로 실행**
```sh
docker compose up --build   # app + postgres:16
```

**테스트·벤치마크**
```sh
./gradlew test        # 도메인 규칙, 에이전트 루프(가짜 LLM), HTTP 통합 테스트(MockMvc + H2)
./gradlew benchmark   # evaluation/results/offline_benchmark.json 생성
```

**배포:** AWS Lightsail 서버 한 대에 app + PostgreSQL + Caddy(HTTPS)를 Docker Compose로 운영합니다. `main`에 푸시하면 GitHub Actions가 테스트 → 이미지 빌드 → GHCR 푸시 → 서버 재시작 → 헬스 체크까지 자동으로 진행합니다. DB는 매일 자동 백업합니다. 설정 방법은 [docs/DEPLOY_AWS.md](docs/DEPLOY_AWS.md)를 보세요.

## 6. 프로젝트 발전 과정
1. **아이디어 검증 (`notebooks/`):** LangChain + Gemini로 코디 제안 → 키워드 추출 → 쇼핑 검색을 실험했습니다. 크롤링 차단과 JSON 파싱 실패 같은 한계를 확인했습니다.
2. **Python MVP:** FastAPI + Streamlit. LLM은 의도 분류만 하고 코디는 카테고리 조합을 정렬하는 수준이었습니다. 네온 그린 상의 + 레드 스커트가 1순위로 나오는 문제가 있었고, 이 방식은 지금 `Baseline`으로 보존해 비교 기준으로 씁니다.
3. **Python 에이전트 버전:** tool-calling 에이전트, 가드레일, 평가 파이프라인 개념을 검증했습니다.
4. **현재 (Kotlin + Spring Boot):** 운영 가능한 백엔드로 다시 설계했습니다. JPA/Flyway, PostgreSQL, 인증, 사용량 제한, 지표, Docker, CI/CD, AWS Lightsail 배포를 갖췄습니다.

## 7. 한계와 다음 단계
- 색 조화는 설명 가능한 휴리스틱입니다. 다음 단계는 사용자 피드백(👍/👎)을 모아 랭커를 학습하는 것입니다.
- 이미지는 지금 DB(bytea)에 저장합니다. 사용자가 늘면 S3 + 사전 서명 URL로 옮깁니다.
- 지금은 비용을 아끼려고 서버 한 대에 DB를 같이 운영합니다. 트래픽이 늘면 관리형 DB(RDS)와 여러 대 서버(로드 밸런서)로 분리하는 것이 다음 단계입니다. 앱은 `DATABASE_URL`만 바꾸면 되도록 설계했습니다.
- 옷장 검색은 키워드·필터 기반입니다. 옷이 수백 벌이 되면 임베딩 검색(pgvector)으로 확장합니다.
- 에이전트 실행은 요청 스레드에서 동기로 처리합니다. 긴 작업은 비동기 잡과 SSE 스트리밍으로 바꿀 수 있습니다.
