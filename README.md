# MP3 분할 (30분 단위)

Tag Editor와 같은 스타일로 만든 개인용 Android 앱입니다.

## 기능
- **파일 직접 선택**: 사용자가 원하는 MP3를 골라 분할
- **Download 폴더 검색**: 버튼으로 Download 폴더에서 30분 넘는 MP3만 검색 (앱 시작 시 자동 검색 없음)
- 선택한 파일을 **30분 단위**로 자름 (예: 73분 → 30 + 30 + 13)
- 원본 파일이 있는 위치에 `분할mp3` 폴더를 만들고  
  `파일명_분할1.mp3`, `파일명_분할2.mp3` … 형태로 **새 파일만** 저장
- **원본은 절대 삭제·수정·편집하지 않음** (FFmpeg `-c copy`로 재인코딩 없이 복사·자르기, 메타데이터 유지)

## 권한
- 음악 읽기 권한
- **모든 파일 액세스** (MANAGE_EXTERNAL_STORAGE) — 원본 옆 폴더에 쓰기 위해 필요

## 빌드
Android Studio에서 열고 그대로 실행하거나, GitHub Actions로 debug APK를 받을 수 있습니다.

```bash
./gradlew assembleDebug
```

## 패키지
`com.ss2ux.mp3split`
