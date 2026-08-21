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

### 1-1) 사진·동영상 LAN 백업 PC 서버

사진과 동영상은 Render를 거치지 않고 같은 Wi-Fi의 PC로 직접 보낼 수 있습니다.

```powershell
.\start-local-backup.bat
```

서버 창에 한 번 출력되는 `pairing key`를 Android 설정의 `PC 인증 키`에 입력하세요.
앱의 `PC 자동 찾기`를 누르면 mDNS로 이 PC를 찾고, 찾지 못하면 `http://PC의-LAN-IP:3000`을 직접 입력할 수 있습니다.
백업 파일은 기본적으로 PC의 `Pictures\AI Smart Schedule Backups\photos` 및 `videos`에 저장됩니다.
`LOCAL_BACKUP_DIR` 환경변수로 저장 위치를 바꿀 수 있습니다.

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
| 사진·동영상 백업 | MediaStore → 같은 Wi-Fi PC의 LAN 백업 서버 직접 전송 |
| Heartbeat | 1분 주기 온/오프라인 표시 |
| 관제 대시보드 | 알림·사진·시간표·원격 ON/OFF·전체 삭제 |

## 구조

```
ai-smart-schedule-assistant/
├── app/                    # Android (Kotlin)
├── dashboard/
│   ├── server.js           # Express API + 컴시간 크론 + LAN 백업 API
│   ├── localBackupService.js # pairing token, mDNS, 안전한 파일 저장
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
| POST | /api/local-backup/pair | PC pairing key 인증 |
| GET | /api/local-backup/health | LAN 백업 PC 연결 테스트 |
| POST | /api/local-backup/upload | 인증된 LAN 사진·동영상 청크 수신 |
| POST | /api/heartbeat | 생존 신호 |
| DELETE | /api/delete-data | 사용자 기록·파일 전체 삭제 |
| GET | /api/stream/:userId/:file | 이미지/파일 스트리밍 |

## 실기기 권한

앱 최초 실행 시 다음을 허용해야 합니다.

- 알림 접근 권한 (설정 → 알림 접근)
- 사진 읽기

사진 읽기 권한은 사진·동영상 자동 백업에만 사용합니다. Android 14에서 `선택한 사진`만 허용하면 선택된 항목만 백업됩니다.
연락처·통화기록 권한은 요청하지 않습니다.

## LAN 백업 동작과 보안

- 자동 백업은 WorkManager가 Wi-Fi 조건에서만 실행하며, Android 모바일 데이터에서는 전송하지 않습니다.
- MediaStore URI, 수정 시각, 크기, MIME을 해시한 media ID를 Android와 PC가 공유합니다. PC와 Android 양쪽에 성공 기록을 남기므로 이미 성공한 항목은 다시 보내지 않습니다.
- 실패한 항목은 성공 기록을 남기지 않아 다음 실행에서 재시도합니다.
- PC 서버는 첫 실행 시 `dashboard/.local-backup-token`을 생성하고, 토큰이 없는 업로드를 거부합니다. 토큰 파일은 Git에 포함되지 않습니다.
- 파일명은 경로 구분자를 제거하고 PC 백업 폴더 아래의 `photos` 또는 `videos`로만 저장합니다. media ID를 파일명 앞에 붙여 같은 이름의 파일도 덮어쓰지 않습니다.
- LAN 백업 모드에서는 기존 Render용 `/api/upload-file` 경로를 비활성화합니다.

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
