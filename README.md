# AI 스마트 시간표 비서

안드로이드 앱 + PC Express 관제 대시보드 통합 프로젝트입니다.

## 빠른 시작

### 1) PC 서버 실행

```powershell
cd dashboard
npm install
npm start
```

브라우저: `http://localhost:3000`

### 2) Android 앱

1. Android Studio에서 프로젝트 루트(`ai-smart-schedule-assistant`) 열기
2. `Constants.kt`의 `CLOUD_SYNC_BASE_URL` 설정
   - 에뮬레이터: `http://10.0.2.2:3000/`
   - 실제 기기: `http://192.168.35.170:3000/` (PC LAN IP로 변경)
3. Rebuild 후 실행

### 3) 외부(Netlify) 대시보드

`dashboard/public/config.js`에서 주석 해제:

```js
window.API_BASE = 'http://192.168.35.170:3000';
```

---

## 기능 요약

| 기능 | 설명 |
|------|------|
| 컴시간알리미 연동 | 학교 검색 → 매일 06:00 자동 동기화 + 앱/대시보드 실시간 시간표 |
| 전체 알림 수집 | 모든 앱 알림 → `/api/notification` |
| 사진·동영상 백업 | MediaStore → Wi-Fi에서 사용자 Google Drive로 직접 전송 |
| Heartbeat | 1분 주기 온/오프라인 표시 |
| 관제 대시보드 | 알림·사진·시간표·원격 ON/OFF·전체 삭제 |

## 구조

```
ai-smart-schedule-assistant/
├── app/                    # Android (Kotlin)
├── dashboard/
│   ├── server.js           # Express API + 컴시간 크론
│   ├── comciganService.js
│   ├── public/             # 관리자 웹 UI
│   ├── data/               # userId별 JSON
│   └── uploads/[userId]/   # 기존 Render/레거시 미디어 저장 경로
└── scripts/setup-all.ps1   # 의존성 일괄 설치
```

## 주요 API

| Method | Path | 용도 |
|--------|------|------|
| POST | /api/register | 회원가입 (학교 정보 포함 가능) |
| POST | /api/login | 로그인 |
| GET | /api/comcigan/search | 학교명 검색 |
| POST | /api/profile/school | 학교·학년·반 저장 + 동기화 |
| POST | /api/comcigan/sync | 수동 시간표 동기화 |
| GET | /api/profile/schedule-data | 시간표 조회 |
| POST | /api/notification | 전체 앱 알림 수신 |
| POST | /api/upload-file | 청크 사진 업로드 |
| POST | /api/heartbeat | 생존 신호 |
| DELETE | /api/delete-data | 사용자 기록·파일 전체 삭제 |
| GET | /api/stream/:userId/:file | 이미지/파일 스트리밍 |

## 실기기 권한

기존 알림 연동 기능을 사용할 때는 알림 접근 권한이 필요합니다. 사진 권한은 앱 시작 시 자동으로 요청하지 않고, 설정에서 `자동 백업` 또는 `지금 백업`을 선택할 때만 요청합니다.

- 알림 접근 권한 (설정 → 알림 접근)
- 사진·동영상 읽기 (Drive 백업 사용 시)

사진 읽기 권한은 사진·동영상 자동 백업에만 사용합니다. Android 14에서 `선택한 사진`만 허용하면 선택된 항목만 백업됩니다.
연락처·통화기록 권한은 요청하지 않습니다.

## Google Drive 직접 백업 설정

사진·동영상 백업은 PC나 Render를 거치지 않고 Android에서 Google Drive API로 직접 전송합니다.

1. Google Cloud Console에서 프로젝트를 만들거나 기존 프로젝트를 선택합니다.
2. **Google Drive API**를 사용 설정합니다.
3. Google Auth Platform에서 앱 이름·지원 이메일·대상을 설정합니다.
4. Data Access에 `https://www.googleapis.com/auth/drive.file` 범위를 추가합니다.
5. 테스트 상태라면 사용할 Google 계정을 Test users에 추가합니다.
6. OAuth Client에서 **Android** 클라이언트를 만들고 다음 값을 등록합니다.
   - Package name: `com.aischedule.assistant`
   - SHA-1: `.\gradlew.bat signingReport`의 디버그 SHA-1 또는 Play App Signing의 배포 SHA-1
7. 앱 설정에서 `Google Drive 연결`을 누르고 계정을 선택한 뒤 자동 백업을 켭니다.

Android OAuth 클라이언트 ID를 소스 코드에 넣거나 `google-services.json`을 추가할 필요는 없습니다. 서비스 계정 JSON 키도 이 Android 백업 방식에는 사용하지 않습니다. 패키지명과 서명 SHA-1이 정확히 일치해야 합니다.

로컬 디버그 APK와 Play 내부 테스트 APK/AAB는 서명이 다릅니다. 같은 Cloud 프로젝트에 Android OAuth 클라이언트를 각각 만들고, 로컬 테스트에는 `signingReport`의 SHA-1을, Play 배포에는 Play Console의 **앱 무결성 → 앱 서명 키 인증서 SHA-1**을 등록합니다.

## Drive 백업 동작과 보안

- 자동 백업은 WorkManager가 Wi-Fi 조건에서만 실행하며, Android 모바일 데이터에서는 전송하지 않습니다. 각 Drive 요청의 DNS 조회와 소켓도 확인된 Wi-Fi 네트워크에 묶고, VPN이 기본 경로인 동안에는 백업을 잠시 멈춥니다.
- 앱이 요청하는 Drive 권한은 앱이 생성한 파일만 관리하는 `drive.file` 범위입니다.
- Drive access token은 앱 설정에 영구 저장하지 않고 Google Play Services에서 작업 시점마다 받습니다.
- Drive의 `AI Smart Schedule Backups/Photos` 및 `Videos` 폴더에 저장합니다.
- MediaStore URI, 수정 시각, 크기, MIME을 해시한 media ID를 계정별 로컬 기록과 Drive `appProperties`에 저장하므로 앱 재설치나 재시도에서도 중복을 확인할 수 있습니다.
- 실패한 항목은 성공 기록을 남기지 않아 다음 실행에서 재시도합니다.
- 사진과 동영상은 Google Drive resumable upload로 나누어 전송합니다.
- 권한이 취소되거나 계정 연결이 만료되면 백그라운드에서 로그인 화면을 띄우지 않고 앱 설정에 재연결 필요 상태를 표시합니다.

## Play 내부 테스트 확인사항

- 앱은 2026년 Play 제출 요건에 맞춰 `compileSdk`/`targetSdk` 36으로 빌드합니다.
- Play Console의 사진 및 동영상 권한 선언에서 **사용자가 명시적으로 켜는 지속적인 사진·동영상 자동 백업**이 핵심 사용 사례임을 설명해야 합니다. Photo Picker만으로는 백그라운드에서 새 미디어를 계속 확인할 수 없다는 점도 함께 설명합니다.
- Android 14에서 사용자가 `선택한 사진`만 허용하면 앱은 그 항목만 볼 수 있으므로, 이후 생성된 사진이 자동 백업 대상에 포함되지 않을 수 있습니다.
- Foreground service 선언에는 `dataSync`를 선택하고, 큰 사진·동영상의 Drive 전송 중 진행 알림을 표시하기 위해 사용한다고 설명합니다.
- Data safety 양식에는 사진·동영상이 개발자 서버가 아닌 사용자가 연결한 Google Drive로 직접 전송된다는 실제 흐름을 기준으로 답변합니다.
- OAuth 앱이 Testing 상태라면 내부 테스터의 Google 계정을 모두 Test users에 추가해야 합니다.

## 설정 파일

| 파일 | 용도 |
|------|------|
| `app/.../Constants.kt` | PC 서버 URL, Gemini API 키 |
| `dashboard/public/config.js` | 외부 대시보드용 API 주소 |
| `local.properties` | Android SDK 경로 (예시: `local.properties.example`) |

## 일괄 설치 스크립트

Node.js가 설치되어 있다면:

```powershell
.\scripts\setup-all.ps1
```
