# AWS 배포 가이드: Lightsail 무료 플랜으로 0원 운영

## 한눈에 보기

```text
사용자 ──HTTPS──▶ AWS Lightsail 서버 1대 (Ubuntu, Docker)
                   ├── caddy    : 443, HTTPS 인증서 자동 발급, 리버스 프록시
                   ├── app      : 소리옷 Spring Boot (GHCR 이미지)
                   ├── db       : PostgreSQL 16 (외부 비공개, 매일 백업)
                   └── (나중에) posture : 자세 교정 스터디 프로젝트

개발자 ──git push main──▶ GitHub Actions: 테스트 → 이미지 빌드·푸시 → SSH로 서버 재시작 → 헬스 체크
```

## 비용 계획

| 단계 | 서버 | 월 요금 | 실제 부담 |
|---|---|---|---|
| 지금: 소리옷만 | Lightsail 2GB | 12달러 | **0원** (가입 크레딧 100달러로 8개월분) |
| 자세 교정 프로젝트 추가 후 | Lightsail 4GB | 24달러 | **0원** (추가 크레딧 100달러까지 받으면 충분) |

- AWS 신규 계정은 가입할 때 100달러, 서비스를 체험하면서 최대 100달러를 더 받습니다.
- 무료 플랜은 **가입 후 6개월이 지나거나 크레딧을 다 쓰면 종료**됩니다. 그전까지는 요금이 청구되지 않습니다.
- 6개월 뒤에도 계속 운영하려면 유료 플랜으로 바꿔야 합니다. 남은 크레딧은 가입 후 12개월까지 쓸 수 있습니다. 운영하지 않을 거라면 그 전에 서버를 삭제하세요. 일정은 8단계에 정리했습니다.
- Gemini API는 Google 요금이라 AWS 크레딧과 별개입니다. 무료 키를 쓰면 요금은 없고 호출 제한(429)만 있습니다.

---

## 1. AWS 계정 만들기 (무료 플랜)
1. https://aws.amazon.com 에서 **계정 생성**을 누르고, 플랜 선택에서 **무료 플랜(Free plan)**을 고릅니다. 카드 등록은 본인 확인용이고, 무료 플랜에서는 청구되지 않습니다.
2. 로그인한 뒤 오른쪽 위 리전을 **아시아 태평양(서울)**으로 바꿉니다.
3. **Billing and Cost Management → Credits**에서 100달러 크레딧과 만료일을 확인합니다. 같은 화면에서 추가 크레딧을 받는 체험 과제(예산 설정, EC2·Bedrock 사용 등)를 볼 수 있습니다. 4GB로 올릴 계획이 있다면 미리 해 두세요.
4. **Budgets → 예산 생성**에서 월 10달러 알림을 만듭니다. 크레딧이 얼마나 빠지는지 메일로 받을 수 있습니다. 이것도 추가 크레딧 과제 중 하나입니다.

## 2. GitHub에 코드 올리기
```sh
cd ~/Desktop/outfit
git init && git add .
git status            # 주의: 목록에 .env, data/가 없어야 합니다 (.gitignore로 제외됨)
git commit -m "소리옷: Kotlin/Spring Boot AI 옷장 에이전트"
git branch -M main
git remote add origin https://github.com/<내 아이디>/soriot.git
git push -u origin main
```
푸시하면 **Actions 탭**에서 CI(테스트 + 벤치마크)가 돕니다. 배포는 서버가 아직 없어서 실패하는 게 정상입니다.

## 3. Lightsail 서버 만들기
Lightsail 콘솔(https://lightsail.aws.amazon.com) → **인스턴스 생성**
- 위치: 서울(ap-northeast-2)
- 플랫폼: **Linux/Unix**, 블루프린트: **OS 전용 → Ubuntu 24.04 LTS**
- SSH 키: 기본 키를 그대로 쓰고 **다운로드**합니다(예: `LightsailDefaultKey-ap-northeast-2.pem`). 다시 받을 수 없으니 잘 보관하세요.
- 플랜: **듀얼 스택, 2GB 메모리 (월 12달러)**
- 이름: `soriot`

생성되면 다음 두 가지를 설정합니다.
1. **네트워킹 탭 → 고정 IP 생성 → 이 인스턴스에 연결.** 인스턴스에 연결된 고정 IP는 무료이고, 재시작해도 주소가 바뀌지 않습니다.
2. **네트워킹 탭 → IPv4 방화벽**에 **HTTPS(443)**를 추가합니다. SSH(22)와 HTTP(80)는 기본으로 열려 있습니다.

## 4. 서버 초기 설정 (한 번만)
```sh
chmod 400 ~/Downloads/LightsailDefaultKey-ap-northeast-2.pem
ssh -i ~/Downloads/LightsailDefaultKey-ap-northeast-2.pem ubuntu@<고정 IP>
```
여기부터는 서버 안에서 실행합니다.
```sh
# Docker 설치
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker ubuntu && newgrp docker

# 2GB 메모리 보완용 스왑 2GB (JVM + PostgreSQL 여유분)
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

# 배포 폴더와 비밀값 파일
sudo mkdir -p /opt/soriot && sudo chown ubuntu:ubuntu /opt/soriot
openssl rand -hex 24      # ← 출력값을 DB 비밀번호로 쓰세요
nano /opt/soriot/.env
```
`/opt/soriot/.env` 내용 (값은 본인 것으로):
```sh
GOOGLE_API_KEY=...
GEMINI_MODEL=gemini-3.6-flash
GEMINI_FALLBACK_MODEL=          # 선택: 429·장애 때 자동으로 쓸 보조 모델
GEMINI_LIGHT_MODEL=             # 선택: 인사·잡담용 가벼운 모델 (모델 라우팅)
OPENAI_API_KEY=                 # 선택: Gemini 장애 시 넘어갈 2순위 공급자 키
OPENAI_BASE_URL=https://api.openai.com/v1
OPENAI_MODEL=                   # 선택: 그 공급자 문서에 나온 모델 이름
SERPAPI_KEY=...
POSTGRES_PASSWORD=<위에서 만든 랜덤 문자열>
DOMAIN=<도메인 또는 13-125-10-7.sslip.io>
DAILY_AI_LIMIT_PER_USER=30
DAILY_AI_LIMIT_TOTAL=500
```
```sh
chmod 600 /opt/soriot/.env
```
비밀값은 이 서버 파일에만 있고 Git에는 절대 들어가지 않습니다.

**도메인:** 도메인이 있으면 DNS에 A 레코드로 고정 IP를 연결하세요. 없으면 고정 IP의 점(.)을 대시(-)로 바꾼 `13-125-10-7.sslip.io` 같은 주소를 쓰면 바로 동작합니다. Caddy가 처음 뜰 때 Let's Encrypt 인증서를 자동으로 받습니다.

## 5. GitHub Actions 비밀값 등록 → 첫 배포
GitHub 저장소 → **Settings → Secrets and variables → Actions → New repository secret**

| 이름 | 값 |
|---|---|
| `SERVER_HOST` | 고정 IP |
| `SERVER_USER` | `ubuntu` |
| `SERVER_SSH_KEY` | `.pem` 파일 내용 전체 (`-----BEGIN` ~ `END-----` 포함) |

그다음 **Actions → Deploy to AWS Lightsail → Run workflow**를 누르거나 `main`에 다시 푸시합니다.
워크플로가 이미지를 빌드해 GHCR에 올리고, 서버에서 새 이미지로 띄운 뒤 `/actuator/health`가 UP이 될 때까지 기다립니다.

`https://<DOMAIN>`에 접속해 회원가입 → 데모 옷장 → 채팅까지 확인하면 끝입니다.

> SSH(22)는 GitHub Actions가 접속해야 해서 전체에 열려 있습니다. Ubuntu는 비밀번호 로그인이 꺼져 있고 키로만 들어갈 수 있으므로, 키 파일만 잘 보관하면 됩니다.

## 6. 백업 켜기 (한 번만)
배포 후 서버에서 아래를 실행하면 매일 새벽 4시 30분에 DB를 덤프하고, 최근 7개를 보관합니다.
```sh
(crontab -l 2>/dev/null; echo "30 4 * * * /opt/soriot/backup.sh >> /opt/soriot/backups/cron.log 2>&1") | crontab -
/opt/soriot/backup.sh     # 지금 한 번 테스트
```

## 7. 운영 명령어 (서버 안에서)
```sh
cd /opt/soriot
docker compose -f docker-compose.prod.yml ps                  # 상태
docker compose -f docker-compose.prod.yml logs -f app         # 실시간 로그 (agent_turn 줄에 지연·토큰·도구 호출)
docker compose -f docker-compose.prod.yml restart app         # .env 수정 후 재시작
free -h && docker stats --no-stream                           # 메모리 사용량

# 운영 지표 (외부에는 비공개)
docker compose -f docker-compose.prod.yml exec app wget -qO- localhost:8080/actuator/metrics/soriot.agent.latency
docker compose -f docker-compose.prod.yml exec app wget -qO- localhost:8080/actuator/metrics/soriot.agent.tool.calls
```

장애가 나면 이 순서로 확인합니다.
1. `ps`로 컨테이너 상태를 봅니다.
2. `logs app`에서 `gemini_error status=429`나 `provider_unavailable`을 찾습니다.
3. AI 응답이 실패하면 `.env`의 키와 모델명을 확인합니다.
4. 메모리가 부족하면 `docker stats`로 확인합니다.

## 8. 자세 교정 프로젝트 추가하기
1. Lightsail 콘솔에서 **스냅샷 생성 → 스냅샷에서 새 인스턴스(4GB 플랜)**를 만들고, 고정 IP를 새 인스턴스로 옮깁니다. 확인이 끝나면 옛 인스턴스와 스냅샷을 삭제합니다.
2. `docker-compose.prod.yml`의 `posture` 서비스와 `Caddyfile`의 두 번째 사이트 블록 주석을 풀고, `.env`에 `POSTURE_DOMAIN`을 추가합니다.
3. DB가 필요하면 같은 PostgreSQL에 데이터베이스를 하나 더 만듭니다.
   ```sh
   docker compose -f docker-compose.prod.yml exec db createdb -U soriot posture
   ```

## 9. 일정 관리 (중요)
| 시점 | 할 일 |
|---|---|
| 가입 당일 | 크레딧 만료일을 달력에 적어 두기 (Billing → Credits) |
| 매달 | Budgets 메일로 크레딧 잔액 확인 |
| **가입 후 5개월** | 계속 운영할지 결정. 계속하려면 유료 플랜으로 전환(남은 크레딧은 12개월까지 사용), 아니면 아래 정리 진행 |
| 종료할 때 | `backup.sh`로 최종 백업을 받아 내 컴퓨터로 복사(`scp`) → Lightsail 인스턴스 삭제 → 고정 IP 릴리스 (연결되지 않은 고정 IP는 요금이 붙습니다) |
