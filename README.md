<div align="center">

<br/>

<img src="Logo.png" alt="Manychord 로고" width="160" />

# Manychord

**모든 기기에서 즐기는 무료·오픈소스 무손실 음악 플레이어**

Android · iOS · Windows · macOS · Linux · Android TV · Wear OS

<br/>

[![Latest Release](https://img.shields.io/github/v/release/HJenry9193/Manychord?style=for-the-badge&labelColor=0d1117)](https://github.com/HJenry9193/Manychord/releases/latest)
[![License](https://img.shields.io/github/license/HJenry9193/Manychord?style=for-the-badge&labelColor=0d1117)](https://github.com/HJenry9193/Manychord/blob/main/LICENSE)
[![Downloads](https://img.shields.io/github/downloads/HJenry9193/Manychord/total?style=for-the-badge&labelColor=0d1117)](https://github.com/HJenry9193/Manychord/releases)

</div>

---

## 소개

**Manychord**는 광고나 구독 없이 고음질 음악을 감상할 수 있는 오픈소스 멀티플랫폼 음악 앱입니다.  
Kotlin Multiplatform과 Compose Multiplatform을 기반으로 제작되어 스마트폰, 태블릿, PC, TV, 스마트워치까지 하나의 일관된 경험을 제공합니다.

---

## 주요 기능

### 음질 & 재생
- **Hi-Res 무손실 스트리밍**: 내장 **Tidal / Qobuz** 무손실(FLAC / ALAC) 지원 및 YouTube Music 자동 폴백
- **단어별 싱크 가사**: 실시간 단어·음절 단위 하이라이트, 번역 및 발음 표기 지원
- **오프라인 저장**: 메타데이터·앨범 아트가 포함된 트랙 다운로드 및 **오프라인 가사 일괄 다운로드**
- **끊김 없는 재생(Gapless)**, 크로스페이드(0~12초), 재생 속도 조절, 무음 건너뛰기, 취침 타이머
- **노래방 모드(Karaoke)**: 온디바이스 AI 보컬 분리 기능 ([docs/KARAOKE.md](docs/KARAOKE.md))
- **리버브(Reverb)** & 시스템 이퀄라이저 연동 ([docs/REVERB.md](docs/REVERB.md))
- **음악 인식**: 주변에서 들리는 곡을 찾아 바로 재생

### Manychord 전용 기능
- **멀티 디바이스 Handoff & 설정 동기화**: 스마트폰·노트북·데스크톱 간 기기 목록(Roster) 관리, 재생 상태 이어듣기, 앱 설정 동기화
- **데스크톱 내장 WireGuard VPN / 프록시**: `.conf` 파일 선택만으로 앱 내 Go 기반 WireGuard 엔진 연결 (연결 실패 시 직접 연결로 자동 폴백)
- **데스크톱 한국어 지원**: 한국어 UI 및 데스크톱 환경에서의 원클릭 Tidal/Qobuz 인증 지원
- **다양한 앱 아이콘 테마**: 새 Manychord 4막대 아이콘 기반 Default, Liquid Glass, Samsung Glass, Pixel Glass 스타일 제공

### 외부 서비스 연동
- **Google 계정 로그인** (맞춤 추천)
- **Spotify 연동** (플레이리스트 및 좋아요 표시한 곡 가져오기)
- **Discord Rich Presence** (실시간 재생 곡 표시)
- **Last.fm / ListenBrainz** 스크로블링

---

## 다운로드

최신 버전은 [GitHub Releases](https://github.com/HJenry9193/Manychord/releases/latest)에서 받을 수 있습니다.

| 플랫폼 | 설치 파일 | 비고 |
|---|---|---|
| **Android** | `Manychord-<version>-android-arm64.apk` | "출처를 알 수 없는 앱 설치" 허용 필요 |
| **iOS (iPhone / iPad)** | `Manychord-<version>-ios.ipa` | 서명되지 않은 IPA — SideStore로 설치 |
| **Windows** | `.exe`, `.msi`, 포터블 `.zip` | 관리자 권한 없이 설치 및 실행 가능 |
| **macOS** | `.dmg`, `.pkg` | 실행 차단 시 `xattr -cr /Applications/Manychord.app` |
| **Linux** | `.AppImage`, `.deb`, `.rpm` | 배포판에 맞는 패키지 선택 |
| **Android TV** | `Manychord-<version>-android-tv-*.apk` | `adb install` 또는 파일 관리자로 설치 |
| **Wear OS** | `Manychord-<version>-wear-os.apk` | 무선 디버깅(ADB)으로 설치 |

---

## iPhone 설치 방법 (SideStore)

iOS용 `.ipa` 파일은 [SideStore](https://sidestore.io)를 통해 기기에서 직접 서명하고 자동 갱신할 수 있습니다.

**SideStore 소스 주소:**
```text
https://raw.githubusercontent.com/HJenry9193/Manychord/main/sidestore/source.json
```

1. SideStore의 **Sources → +** 에서 위 주소를 추가합니다.
2. 목록에서 **Manychord**를 선택해 설치합니다.
3. 이후 새 버전이 릴리스되면 SideStore 소스가 자동으로 업데이트됩니다.

---

## 라이선스 및 고지

- 이 프로젝트는 **GNU General Public License v3.0 (GPLv3)** 라이선스로 배포됩니다. 자세한 내용은 [LICENSE](LICENSE)를 참고하세요.
- Manychord는 독립적인 오픈소스 클라이언트이며 Google, YouTube, Spotify, Tidal, Qobuz 등과 어떠한 공식 제휴 관계도 없습니다.
