# 여기닷 (Yeogidot) Backend

사진의 촬영 시간과 위치로 여행을 정리하는 서비스의 REST API 서버입니다.
사진을 올리면 날짜별 여행 기록과 지도가 만들어지고, 공개 링크로 공유할 수 있습니다.

| 기간 | 역할 |
| --- | --- |
| 2025.11 ~ 2026.02 | 3인 공동 개발. 사진 업로드와 조회, 여행 기능 확장, 배포 자동화 참여 |
| 2026.03 ~ 현재 | 백엔드 개발, 배포, 운영 단독 담당 |

## 핵심 결과

| 문제 | 한 일 | 결과 |
| --- | --- | --- |
| **1.** 지운 사진 파일이 저장소에 남을 수 있음 | 삭제 작업을 DB에 남기고 재시도 (Transactional Outbox) | 운영 회원 탈퇴에서 작업 4건 완료, 공개 주소 8개 모두 404 |
| **2.** 여러 장 업로드에 다른 사용자가 밀림 | 사용자별로 한 장씩 번갈아 처리 | 운영 측정에서 1장 차례 대기 중앙값 7.7초 → 0.1초 |
| **3.** 사진 45장 안팎부터 업로드 실패 | 운영 Nginx 로그로 원인을 찾고 서버 장수 한도 수정 | 서버는 100장까지 받음, 앱 쪽 수정은 미적용 |
| **4.** 사진을 지우면 일기도 사라짐 | 일기가 있는 날은 남기도록 수정 | 배포 후 운영 앱에서 일기 유지 확인 |

## 시스템 구성

![시스템 구성도](images/architecture.png)

번호는 위 핵심 결과의 문제가 있던 위치입니다. 점선은 배포 경로입니다.

## 기술 스택

| 구분 | 기술 |
| --- | --- |
| 백엔드 | ![Java 21](https://img.shields.io/badge/Java_21-ED8B00?style=flat-square&logo=openjdk&logoColor=white) ![Spring Boot](https://img.shields.io/badge/Spring_Boot-6DB33F?style=flat-square&logo=springboot&logoColor=white) ![Spring Security](https://img.shields.io/badge/Spring_Security-6DB33F?style=flat-square&logo=springsecurity&logoColor=white) ![Spring Data JPA](https://img.shields.io/badge/Spring_Data_JPA-6DB33F?style=flat-square&logo=spring&logoColor=white) ![Gradle](https://img.shields.io/badge/Gradle-02303A?style=flat-square&logo=gradle&logoColor=white) |
| 데이터 | ![MySQL](https://img.shields.io/badge/MySQL-4479A1?style=flat-square&logo=mysql&logoColor=white) ![Redis](https://img.shields.io/badge/Redis-FF4438?style=flat-square&logo=redis&logoColor=white) |
| 인프라 | ![Oracle Cloud](https://img.shields.io/badge/Oracle_Cloud-F80000?style=flat-square) ![Nginx](https://img.shields.io/badge/Nginx-009639?style=flat-square&logo=nginx&logoColor=white) ![Cloudflare R2](https://img.shields.io/badge/Cloudflare_R2-F38020?style=flat-square&logo=cloudflare&logoColor=white) ![GitHub Actions](https://img.shields.io/badge/GitHub_Actions-2088FF?style=flat-square&logo=githubactions&logoColor=white) |
| 외부 API | ![Kakao Local API](https://img.shields.io/badge/Kakao_Local_API-FFCD00?style=flat-square&logo=kakao&logoColor=black) |

## 주요 문제 해결

### 1. 지운 사진이 저장소에 남는 문제

**문제** DB에서 사진 정보를 지운 뒤 R2 파일 삭제가 실패하면 파일만 남고, 다시 지울 기록도 없었습니다.

**해결** 사진 정보 삭제와 파일 삭제 작업 저장을 한 트랜잭션으로 묶고, 커밋 뒤 내부 작업자가 파일을 지웁니다(Transactional Outbox). 실패하면 간격을 늘려 재시도하고, 한도를 넘기면 `FAILED`로 남겨 운영 콘솔에서 다시 처리합니다. 작업자가 멈추면 선점 기간이 지난 뒤 다시 가져가고, 결과는 선점 토큰이 맞을 때만 기록합니다.

**결과** 운영에서 테스트 계정을 탈퇴시켜, 삭제 작업 4건이 첫 시도에 끝나고 원본과 썸네일 공개 주소 8개가 모두 404인 것을 확인했습니다. 수정 전 운영 로그에 삭제 실패 기록은 없어 예방 조치입니다.

<details>
<summary>검증 환경과 적용 범위</summary>

| 확인한 상황 | 환경 | 결과 |
| --- | --- | --- |
| DB 롤백 | H2, 모의 저장소 | 사진과 파일 모두 유지 |
| 서버 강제 종료 | 파일 기반 H2 | 네 시점에 JVM을 강제 종료해도 새 JVM에서 작업 복구 |
| 두 작업자 동시 처리 | 로컬 MySQL, 한 JVM의 두 스레드 | 단일 작업과 배치 경쟁을 각각 10회 반복, 중복 선점 없음 |
| 수동 재처리 | 로컬 MySQL, 테스트용 R2 | R2 요청 전 실패를 1회 주입, 재처리로 삭제 완료, 같은 요청 UUID를 다시 보내도 감사 이력 1건 |
| 회원 탈퇴 | 운영 서버, 테스트 계정 | 삭제 작업 4건이 첫 시도에 완료, 공개 주소 8개 모두 404 |

- 적용 범위: 사진 한 장 삭제, 여행 전체 삭제, 일차 삭제, 여행 수정에서 뺀 사진, 회원 탈퇴, 업로드 실패 후 남은 파일
- 파일을 먼저 지우면 이후 DB 처리가 실패했을 때 되돌릴 수 없어 이 방식을 골랐습니다.
- 파일 삭제는 두 번 실행될 수 있어, 파일이 없다는 응답은 완료로 처리합니다.
- 서버 여러 대와 실제 운영 R2 장애 뒤 자동 복구는 검증하지 않았습니다.

</details>

관련 PR: [#39 삭제 복구](https://github.com/yeogidot/yeogidot-backend/pull/39), [#43 수동 재처리](https://github.com/yeogidot/yeogidot-backend/pull/43), [#47 동시 선점 검증](https://github.com/yeogidot/yeogidot-backend/pull/47), [#60](https://github.com/yeogidot/yeogidot-backend/pull/60) [#61](https://github.com/yeogidot/yeogidot-backend/pull/61) [#63](https://github.com/yeogidot/yeogidot-backend/pull/63) [#69](https://github.com/yeogidot/yeogidot-backend/pull/69) 적용 범위 확장

### 2. 여러 장 업로드에 다른 사용자가 밀리는 문제

**문제** 한 사용자가 여러 장을 올리면, 다른 사용자의 사진 1장은 그 업로드가 거의 끝날 때까지 기다렸습니다.

**원인** 동시 처리 3자리(`Semaphore(3)`)에 순서 규칙이 없어, 먼저 온 여러 장이 자리를 계속 차지했습니다. 운영 로그에서 뒤에 온 1장이 앞 사진이 모두 자리를 얻은 뒤에야 처리된 것을 확인했습니다.

**해결** 한도 3은 그대로 두고, 기다리는 사용자끼리 한 장씩 번갈아 처리하게 했습니다(#70). 이어서 서버에서 압축하지 않는 사진만 동시 처리를 10장까지 늘렸습니다(#71).

| 운영 서버 측정 (서버 로그, 각 10회) | 수정 전 | 수정 후 |
| --- | ---: | ---: |
| A가 100장을 올리는 중 도착한 B 1장의 차례 대기 (#70) | 중앙값 7.7초 | 중앙값 0.1초 |
| A 100장의 서버 처리 (#70) | 8.1~9.7초 | 8.2~9.7초 |
| WebP 40장 업로드의 서버 처리 (#71) | 중앙값 4.1초 | 중앙값 2.0초 |

<details>
<summary>설계 이유와 측정 조건</summary>

- 사용자마다 자리를 나눠 주면 혼자 올릴 때도 느려져서, 자리 수가 아니라 순서를 바꿨습니다.
- #71은 운영 로그에서 WebP 1장 처리 시간 대부분이 R2 전송이고 CPU에 여유가 있는 것을 보고 정했습니다. 동시에 처리하는 파일 크기 합계는 150MB로 제한해, 메모리 사용이 이전 최대치(50MB × 3장)를 넘지 않게 했습니다.
- #71 측정 중 업로드 순간 CPU 여유가 최저 4%까지 내려가, 10장보다 늘리지 않았습니다.
- 측정 스크립트로 테스트 계정 두 개가 동시에 API를 호출했고, 사진 정보는 요청 본문으로 보냈습니다. #70은 435KB WebP 100장, #71은 912KB WebP 40장입니다. 서버 1대(CPU 1개) 기준입니다.
- 같은 #70 측정에서 B 1장의 서버 처리 전체는 중앙값 7.9초 → 0.37초였습니다.

</details>

관련 PR: [#70 업로드 순서](https://github.com/yeogidot/yeogidot-backend/pull/70), [#71 동시 처리](https://github.com/yeogidot/yeogidot-backend/pull/71)

### 3. 사진 45장 안팎부터 업로드 실패

**문제** 운영 앱에서 사진 59장을 고르자 한 장도 올라가지 않았습니다.

**원인** 처음에는 Tomcat 한도로 짐작했지만, 운영 Nginx 로그를 보니 앱이 사진 정보를 URL에 실어 보내 요청 줄이 Nginx 한도(8KB)를 넘었습니다(414). 사진 1장당 URL이 약 170~190바이트 늘어 45장 안팎부터 막힙니다.

**해결** URL 문제를 고쳐도 Tomcat 파트 수 기본 한도(50) 때문에 50장부터 500 오류가 나서, 한도를 사진 100장 + 1로 올리고 넘으면 413 `TOO_MANY_FILES`를 돌려주게 했습니다.

**남은 일** 앱이 사진 정보를 본문으로 보내야 하며, 아직 적용되지 않아 앱은 지금도 45장 안팎부터 실패합니다. 본문으로 보내는 측정 스크립트로는 운영에서 100장 업로드가 10회 모두 성공했습니다.

관련 PR: [#67 장수 한도](https://github.com/yeogidot/yeogidot-backend/pull/67)

### 4. 사진을 지우면 일기도 사라지는 문제

**문제** 일차의 마지막 사진을 지우면 그날 쓴 일기도 안내 없이 함께 지워졌습니다.

**원인** 일기는 일차에 cascade로 묶여 있는데, 사진이 0장이 된 일차를 정리하는 두 경로(사진 삭제, 여행 수정)가 일기 유무를 보지 않았습니다. 운영 앱에서 테스트 계정으로 재현했고, MySQL에서 그 일차와 일기가 모두 사라진 것을 확인했습니다.

**해결** 일기가 있는 일차는 남기도록 고쳤고, 배포 후 운영 앱에서 일기가 남는 것을 확인했습니다.

관련 PR: [#68 일기 삭제 수정](https://github.com/yeogidot/yeogidot-backend/pull/68)

## 그 밖의 개선

- **역지오코딩 중복 호출:** 같은 좌표의 Kakao API 호출 3회 → 1회. 조회 메서드끼리 캐시를 함께 쓰고, 같은 서버의 동시 요청은 한 번으로 합칩니다(Single-flight). 실제 Redis와 Kakao API로 비교했습니다. [#37](https://github.com/yeogidot/yeogidot-backend/pull/37)
- **여행 상세 조회:** 한 번 조회할 때 SQL 222회 → 4회. 네 번으로 나눈 Fetch Join을 비교용 지연 로딩 코드와 로컬 MySQL에서 비교한 값이며, 운영 개선 수치가 아닙니다. [#35](https://github.com/yeogidot/yeogidot-backend/pull/35)
- **업로드 중 DB 연결 점유:** 외부 호출을 트랜잭션 밖으로 옮겨, 로컬 실험(동시 업로드 15건)에서 DB 연결 사용이 최대 10개 → 1~2개로 줄었습니다. 운영 장애가 아니라 로컬에서 확인한 구조적 위험입니다. [#66](https://github.com/yeogidot/yeogidot-backend/pull/66)
- **삭제 후 대표사진과 여행기간 불일치:** 일차를 지우면 지워진 사진이 대표사진으로 남고, 사진을 지워 첫날이나 마지막 날이 없어져도 여행기간이 그대로였습니다. 운영 DB에서 각각 1건을 찾아 정리했고, 배포 후 운영 앱에서 두 가지 모두 고쳐진 것을 확인했습니다. [#72](https://github.com/yeogidot/yeogidot-backend/pull/72)
- **운영 중 수정:** WebP 지도 썸네일 녹색 변색 [#65](https://github.com/yeogidot/yeogidot-backend/pull/65), 가입 직후 401 [#62](https://github.com/yeogidot/yeogidot-backend/pull/62), Java 업데이트 후 배포 실패 [#56](https://github.com/yeogidot/yeogidot-backend/pull/56)
- **기능 추가:** 지도용 작은 썸네일 [#58](https://github.com/yeogidot/yeogidot-backend/pull/58), 촬영 날짜를 고치면 해당 일차로 이동 [#64](https://github.com/yeogidot/yeogidot-backend/pull/64), 닉네임 가입과 댓글 작성자 [#59](https://github.com/yeogidot/yeogidot-backend/pull/59)

## 배포와 백업

혼자 운영하기 때문에, 배포가 실패하거나 DB가 망가져도 되돌릴 수 있게 했습니다.

- **배포:** `main`에 반영되면 테스트와 빌드를 다시 돌리고 JAR를 서버에 보냅니다. 등록한 SSH 호스트 키와 전송 파일 체크섬을 확인하고, `flock` 잠금으로 배포가 겹치지 않게 했습니다.
- **배포 확인과 복구:** 새 앱이 `/health/ready`에서 이번 배포 버전을 돌려줘야 배포가 끝납니다. 실패하거나 시간이 넘으면 이전 JAR와 운영 콘솔을 되돌립니다. DB 변경은 되돌리지 않습니다. [#49](https://github.com/yeogidot/yeogidot-backend/pull/49)
- **DB 백업:** 매일 MySQL을 백업해 서버에 14일, 암호화 사본을 별도 R2 버킷에 30일 보관하고 성공과 실패를 이메일로 알리게 했습니다(2026.11.01 적용). 운영 첫 백업을 격리된 로컬 MySQL에 복원해 테이블과 외래 키 참조를 확인했습니다.
