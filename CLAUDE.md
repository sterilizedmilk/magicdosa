# magicdosa — 코드 작업 안내

MTG(모던, 고정 덱 1~4개, 사이드보드 포함 Bo3) 강화학습 AI. Forge에서 학습하고, 공통 프로토콜을 쓰는
엔진(XMage, Arena 자문 모드)이면 어디서든 둔다. 목표는 사람 흉내가 아니라 사람보다 강한 플레이.

## 기준 문서

- 설계 문서 (모든 결정의 출처): https://claude.ai/artifact/E92JE6JZxX2YA8PbQCm8gS
- 선행 사례 조사: https://claude.ai/artifact/FLpGpVZDdwTzFSPTbQStNQ
- 작업 대화 구성: https://claude.ai/artifact/WqTXJCtAiFtsRdovg6PN6T

### 설계 문서: 작업 종류별로 읽을 탭 (2026-11-10, 탭 8개)

필요한 탭만 읽는다. 전체 문서를 통째로 읽지 않는다. 탭 링크는 설계 문서 주소 뒤에 `#<탭 ID>`를 붙인다.

| 탭 (ID) | 내용 | 언제 읽나 |
| --- | --- | --- |
| 개요 (`90cca2a6-073c`) | 목표, 전제, 로드맵, 단계 완료 판정 | 작업 시작 전 항상 |
| 구조·프로토콜 (`271e0e1e-94d9`) | 모듈 구성(adapter/forge, runner/forge), 프로토콜, 결정론 수준, 어댑터 설계 | 모듈·proto·어댑터·재현 작업 |
| 결정 기록 (`17a062f4-2e17`) | 프로토콜 세부 결정 Q1~Q20, 확정된 설계 사항 | 결정 유형·메시지·키를 다룰 때 |
| 그림자·탐색 (`cf0ebe1c-d703`) | 그림자 게임 추적·검증·복구·지문, 탐색 분기, 성능 방침 | 그림자 게임, 탐색, 성능 |
| 관측·행동 (`0a65d0a1-a203`) | 확정 정보 계산, 관측·행동 스키마, 결정 주체 원칙 | 인코더, 관측, 후보, 결정 주체 |
| 학습·평가 (`78483d9c-9a2f`) | belief, 멀리건, Bo3·사이드보딩, 학습·보상, 평가·폴백 검증 | 학습, 평가, belief, 게이트 판정 |
| 미결·리스크 (`7c5fd0bb-1bd6`) | 아직 안 정한 것 | 여기 있는 항목은 임의로 정하지 말고 질문한다 |
| 기록 보관 (`abb124c3-f95a`) | 과거 측정·조사 결과 | 참고용 |

모듈은 adapter/forge(변환 라이브러리)와 runner/forge(실행기)로 나뉘었다(2026-11-10). 설계 문서의 "forge-adapter"는
둘을 함께 가리킨다. 이름이 어긋나면 코드 기준으로 해석한다.

설계를 바꿔야 할 것 같으면 코드에서 임의로 바꾸지 말고 사용자에게 알린다. 설계 결정은 기획 대화에서
정하고 설계 문서에 반영한다. 설계를 바꾸지 않는 구현 메모는 `docs/`에 남겨도 된다.

## 구조

| 경로 | 내용 |
| --- | --- |
| `pom.xml` | Maven 부모 (`magicdosa-parent`). IntelliJ는 저장소 루트를 연다 |
| `proto/magicdosa/v1/` | 프로토콜 (proto3, 외부 엔진은 JSON 매핑) |
| `protocol/` | proto에서 생성한 Java + `Versions.PROTOCOL` |
| `agent-core/` | 탐색, 추론(ONNX), 그림자 게임(내장 Forge), 인코더, 확정 정보, belief |
| `agent-core/src/test/java/magicdosa/agent/{determinism,bench}` | 재현 하네스·벤치 (main 프로그램, `mvn install` 때 실행 안 됨) |
| `adapter/forge/` | Forge ↔ 프로토콜 변환 라이브러리(엔티티 ID, 능력 키, 관측, 사건, 후보, 결정 계층 `AgentPlayerController`, `GameCreation`). agent-core와 runner/forge가 쓴다. agent-core에 의존하지 않는다 |
| `runner/forge/` | 학습·게이트용 실제 Forge 게임 실행(매치, gRPC 클라이언트, 게임 로그, 후보·복사 점검, 하네스) (`adapter/`·`runner/`에는 pom 없음) |
| `python/magicdosa` | 학습, 평가, ONNX 내보내기 (`python/`을 별도 프로젝트로 연다) |
| `forge/` | Forge git 서브모듈 (고정 커밋) |
| `decks/` | 학습 덱 네 개(12-01): 이젯 프로우스, 아조리우스 컨트롤, 야그모스, 락도스 미드레인지. 학습에서 뺀 덱은 `decks/retired/` |

Java 패키지: `magicdosa.protocol`, `magicdosa.agent`, `magicdosa.adapter.forge`, `magicdosa.runner.forge`.
groupId `magicdosa`, Java 17, Maven.

## 명령 (Windows PowerShell, 저장소 루트 기준)

```powershell
.\scripts\install-forge.ps1          # Forge 서브모듈을 로컬 Maven에 설치 (서브모듈 커밋이 바뀔 때마다)
mvn install                          # 전체 빌드 (첫 빌드에서 의존성 조회 실패가 캐시됐으면 -U)
mvn -pl agent-core exec:exec         # 재현 하네스 (기본: decks/ IzzetProwess vs retired/EsperBlink, 40매치 순차 2회 + 8스레드 처리량)
mvn -pl agent-core exec:exec "-Dexec.mainClass=magicdosa.agent.bench.ShadowBench" "-Dexec.args=<절대경로 decks> 200"
mvn -pl agent-core exec:exec "-Dexec.mainClass=magicdosa.agent.AgentCore" "-Dexec.args=--port 50051"   # agent-core gRPC 서버 (1단계: 랜덤 정책)
mvn -pl runner/forge exec:exec   # 1단계 게이트: 랜덤 정책 vs Forge AI (기본 20매치, agent-core를 별도 JVM으로 띄움, 비의도 폴백 0이면 PASS)
mvn -pl runner/forge exec:exec "-Dexec.mainClass=magicdosa.runner.forge.harness.AdapterDeterminism" "-Dexec.args=<절대경로 decks> IzzetProwess.dck retired/EsperBlink.dck 20"
mvn -pl runner/forge exec:exec "-Dexec.mainClass=magicdosa.runner.forge.harness.LogReplay" "-Dexec.args=<절대경로 decks> IzzetProwess.dck retired/EsperBlink.dck 10 <절대경로 빈 로그 폴더>"
mvn -pl runner/forge exec:exec "-Djvm.args=-Xmx1g -Dmagicdosa.agentXmx=1g" "-Dexec.mainClass=magicdosa.runner.forge.harness.AllPairings" "-Dexec.args=<절대경로 decks> 60 <절대경로 빈 로그 폴더> --workers 8 --worker-xmx 2g"   # 16조합 게이트. 조합마다 워커 JVM 하나(동시 8개), 워커마다 agent-core JVM 하나
mvn -pl agent-core exec:exec "-Djvm.args=-Xmx1g" "-Dexec.mainClass=magicdosa.agent.shadow.ShadowCheck" "-Dexec.args=<절대경로 게이트 로그 폴더> --workers 8 --worker-xmx 2g"   # 그림자 검증 ①. 로그 폴더(조합)마다 JVM 하나
cd python; pip install -e ".[dev]"
```

forge-adapter 구현 메모(구성, 대응표 생성, 아직 근사인 부분)는 `docs/forge-adapter.md`. 어댑터 하네스의 마지막 인자로
agent-core 연결을 고른다: `spawn`(기본, 별도 JVM + gRPC), `host:port`, `local`(같은 JVM, gRPC 없음).

- 이 PC에는 PATH에 `mvn`·`java`가 없다. IntelliJ 내장 Maven(`E:\IntelliJ\IntelliJ IDEA 2026.2.3\plugins\maven-plugin\lib\maven3\bin`)과
  `JAVA_HOME=E:\jdk\jdk17`을 셸에서 잡아 쓴다.
- Forge를 띄우는 프로그램은 작업 디렉터리가 `forge/forge-gui`여야 한다(`res/`). agent-core의 exec 설정이 그렇게
  되어 있으므로 `exec.args`의 경로는 절대 경로로 준다.
- 헤드리스 실행 준비: `java.awt.headless=true`, `java.util.Arrays.useLegacyMergeSort=true`,
  `GuiBase.setInterface(new GuiDesktop())`, `FModel.initialize(null, null)`.
- `GameState.applyToGame`은 이름이 `Game`으로 시작하는 스레드에서 불러야 즉시 실행된다.
- git: `forge/` 작업 트리가 커서 `git status`가 느리다. `git status --ignore-submodules=all`을 쓴다.

## Forge 규칙

- `forge/` 안은 수정하지 않고, Forge 클래스를 바꿔 끼우는 패치도 만들지 않는다.
- Forge 문제는 우리 코드에서 우회하거나 업스트림 PR 후보로 사용자에게 알린다. 후보는 `docs/upstream-candidates.md`에 모은다.
- 서브모듈 커밋을 올리면 `agent-core`의 `GameCopier`에 업스트림 변경을 반영하고 순차 재현 하네스를 돌려
  `different=0`을 확인한다.
- 성능 문제는 포크에서 따로 고치지 않는다. 측정 자료를 남기고 사용자에게 알린다(업스트림 논의 대상).

## 지켜야 할 설계 결정 (자세한 내용은 설계 문서의 해당 탭)

- **두 JVM:** runner/forge와 agent-core는 별도 JVM이고 gRPC로 연결한다(Forge 경로는 proto3 바이너리,
  외부 엔진은 JSON). 신경망 추론은 agent-core가 ONNX Runtime으로 한다.
- **인코더는 agent-core 한 곳에만.** Python은 인코딩을 다시 구현하지 않고 agent-core가 쓴 텐서만 읽는다.
- **합법 행동은 엔진이 준다.** AI가 후보를 만들지 않는다.
- **모든 결정은 agent-core가 내린다.** 정책 → 그림자 게임 탐색 → 그림자 게임의 Forge AI(의도된 위임) 순.
  기록은 정책 / 탐색 / 의도된 위임 / 비의도 폴백으로 나누고, 탐색 생략(망 단독)은 따로 표시한다.
  비의도 폴백이 하나라도 있으면 그 평가는 무효다. 조용히 Forge AI로 넘어가는 코드를 만들지 않는다.
- **그림자 게임 (2026-11-10 결정, 그림자·탐색 탭):** 그림자 게임을 이어서 추적하고(그림자 전용 `Game-shadow-*`
  스레드에서 Forge 루프 `PhaseHandler.mainLoopStep()`을 직접 돌린다. 양쪽 좌석은 사건 기록에서 답하는 스크립트
  컨트롤러이고, 답이 아직 없으면 멈춰 기다린다. 결정 요청이 동기화 지점), 매 턴 시작에 `GameMemento`를 저장한다
  (직전 턴 정리 단계 끝의 루프 경계). 복구는 멈춘 컨트롤러가 예외로 스레드를 풀고 Memento 복원 후 루프를 다시 돈다.
  공개 선택은 모두 `ResolutionChoice`로 사건 스트림에 낸다(프로토콜 9, 숨은 선택은 privileged에만).
  결정마다(턴 시작 포함) 공개 정보 지문(L1 기본, L2 객체, L3 합법 행동)을 해시 하나로 비교하고, 다를 때만
  필드 단위 diff로 원인을 기록한다. 불일치 복구: ① 턴 시작 Memento로 되돌려 그 턴 사건 재적용 ② 턴 시작
  스냅샷으로 재생성(숨은 카드는 belief 샘플) ③ 그래도 다르면 그 턴의 남은 결정은 망 단독, '탐색 생략'으로
  원인과 함께 기록. 매 턴 강제 재생성은 2단계 검증의 측정 모드로만 쓴다.
- **엔티티 ID:** 존에 들어갈 때마다 새 ID(규칙 400.7), 존 이동 사건에 `prev_id`. 스택 위 능력도 ID를
  받는다(유발 능력은 유발된 순간). **능력 키**는 엔진 중립 이름: `(oracle_id, 오라클 문구 순번)`,
  키워드는 이름+매개변수. 카드 식별은 Scryfall `oracle_id`.
- **탐색:** agent-core 자체 IS-MCTS. 후보는 합법 행동 전체, 예산은 시간이 아니라 노드 수, 결과는 후보별
  방문 비율(ExIt 정책 정답). Forge `FlatMonteCarloPicker`는 학습 상대·평가 기준선으로만 쓴다.
- **재현:** 학습은 병렬·비재현으로 돌리고 전체 로그를 남긴다. 디버깅은 로그 재생으로 한다. 회귀 테스트는
  단일 스레드 순차 + 시드로 한다(같은 JVM에서 같은 시드를 두 번 돌려 `different=0`). Forge AI의 강제 공격자 순서 경합은
  알려진 원인(`docs/upstream-candidates.md` 23번, `knownCause=N`)으로 따로 세고, 통과 조건은 원인 모르는 차이 0이다(11-30 결정;
  의도와 다른 공격이 실제로 확인되면 그때 고친다).
  결정 경로에 시간 의존 로직(시간 예산, 벽시계)을 넣지 않는다. 탐색 예산은 노드 수다.
  스레드별 난수는 `InheritableThreadLocal`(Forge AI가 결정마다 스레드를 만든다).
  Forge 게임 생성은 `magicdosa.adapter.forge.GameCreation`을 거친다(Game ID 전역 카운터가 동기화되지 않음).
  학습 시드는 재사용하지 않고, 평가 시드 집합과 holdout은 따로 둔다.
- **학습 전용 정보:** 숨은 정보는 `privileged` 블록에만 담고 critic·belief 라벨에만 쓴다. 추론 모드에서
  이 블록이 들어오면 거부한다.
- **버전:** 프로토콜(`Versions.PROTOCOL`), 인코더(`AgentCore.ENCODER_VERSION`), 모델에 각각 버전을 두고
  구조를 바꿀 때마다 올린다. Python 쪽 `magicdosa/versions.py`도 같이 올린다. 게임 시작 시 하나라도
  다르면 게임을 시작하지 않는다.
- **학습 데이터:** agent-core가 게임 종료 시 Apache Arrow 샤드를 쓴다. 프로토콜 로그가 원본이며,
  로그에는 처음부터 결정 응답의 탐색 결과와 `privileged` 블록을 남긴다(방문 비율은 나중에 되살릴 수 없다).

## 지금 단계

0단계(기반 검증) 완료. 1단계(forge-adapter + agent-core 골격) 완료(2026-11-10, protocol 8 / encoder 3 /
vocab 3). 최종 게이트 AllPairings 16×60(8스레드) PASS: 비의도 폴백·거부·미매핑·미분류 0, `cost:*` 위임 0,
게임 복사 실패 0, 순차 재현·로그 재연 통과. 구현 메모와 남은 의도된 위임(`orderCosts`, `chooseNewTargetsFor`)은
`docs/forge-adapter.md`.

2단계(그림자 추적, Forge 대 Forge 지문 검증) 완료(2026-11-24 승인, 커밋 2c023bf, protocol 10 / encoder 4 /
vocab 3). 최종 게이트 fin4: 16조합×60 네 가지(순수 Forge AI, 결정 계층, 랜덤, 그림자 Forge AI) 모두 PASS, 검증 ①·②(오프라인,
실제 게임 중) 첫 시도 100.00%, 원인 모르는 불일치 0, 그림자 승률은 순수 Forge AI −2.09점, 순차 재현·어댑터 재현·로그 재연
동일. 남은 리스크(큰 보드 공격에서 그림자 Forge AI가 10분 안전장치에 걸린 1건)는 3단계에서 다룬다. 보고서:
https://claude.ai/artifact/NRbTKugmT5UTSKjephvyod

3단계(탐색, IS-MCTS) 완료(2026-11-29 승인, main 79c26b4, protocol 20 / encoder 5 / vocab 3 / shard schema 3).
4단계 준비 중 현재 main(12-17): protocol 53(변경 이력은 `Versions.PROTOCOL` 주석; 53 멀리건 핸디캡 `docs/handicap-mulligan.md`, 50 payOrNot 공개, 51 매치 가치 스위치·딜별 가치 분포 기록, 52 스택이 빈 뒤 끊는 플레이아웃 스위치 기록) / encoder 13(encoder 12의 매치 시계, 부여·제거된 능력, 선택 제약, 상대 덱 토큰의 카드별 손패 사전확률에 더해 '낼 수 있음' 입력이 정적 시전 잠금(Teeg, Voice of Victory 등)을 Forge 검사로 반영하고 보호 색을 속성으로 낸다; `docs/encoder.md`) / vocab 8(12-14, 75장 사이드 키, `k:protection:<색>`) / model 6(12-16, 덱 토큰을 묶음별·장수별로 합해 읽는 부분 추가, 4·5 체크포인트는 출력 그대로 읽음; 매치 가치 헤드 자리; 상대 다음 수·손패 헤드는 가중치 0.1로 학습) / shard schema 20. 출발 모델은 start-noaux(encoder 13·vocab 8, 1라운드·2라운드는 `-m5` 파일, 새 빌드는 `-m6` 파일, 출력 동일). 매치 가치(`magicdosa.search.leafValue`)는 기본 game. encoder 12 샤드는 읽기 호환(12-14 사용자 결정). 1세대 자가 대국은 무작위 사이드보딩을 쓴다. encoder 11 모델(gen1)은 거부되며 `magicdosa.widen`으로 넓혀 쓴다, Forge는 최신 master에
로컬 패치 커밋 bb13cb2(2.0.17-SNAPSHOT, 게임별 ID 카운터·`AiCache`; `forge-patches/`로 재생성, 로컬 전용이라 `git submodule update`만으로는
못 받는다). Forge 2.0.16 시절의 기준선·시드 결과는 이어지지 않는다. encoder 6은 전투 계산 특징값
`CombatSummary`(11-29 지시 2번), encoder 7은 입력 보강(결정 맥락 토큰, 쓸 수 있는 마나, 현재 특성, 속성 목록; `docs/encoder.md`),
protocol 26은 엔티티 ID 발급 변경(시작 ID 비밀 순서, 셔플 때 라이브러리 전체 재발급), protocol 27은 탐색 수정(복사본이 실제 세션의 앎을 물려받음, 샤드에 탐색 설정 열), protocol 28 / encoder 8은 입력 추가(상대 쓸 수 있는 마나, 후보별 전투 결과, 묘지 집계, 후보별 지불 후 남는 마나). Forge AI의 smart mulligan은 끈다
(`ForgeAiProfile`, 비교용 `-Dmagicdosa.forgeAi.smartMulligan=true`). 그림자·탐색 복사본 안 실패는 Forge AI로 대체하지 않고
오류로 센다. 이전 encoder 모델(gen3-d 등)은 거부되며 0세대를 새로 만든다.
최종 게이트 ①(11-27 변경: 탐색이 망을 이기는가): Gumbel 1× 대 한 수 앞 가치 탐욕, 같은 리프 모델 gen3-d, 이젯 미러,
좌석 교대, 478판 73.4%(Wilson 95% 69.3–77.2%), SPRT 소급 PASS. 참고 지표 4× 대 1× 58.2%(249판). 보고서:
https://claude.ai/artifact/X9GiZ2yndHnp2bYKHTea1i

탐색의 현재 기본값(3단계에서 정한 것, 계속 유지):
- 기본 탐색은 Gumbel(루트 순차 반감, 비루트 completed-Q, Q 정규화, 사전확률 로짓 0, 정책 헤드 미사용; 11-28 지시 "Gumbel v2").
  같은 카드 후보는 루트에서 한 팔로 묶는다(끄기 `-Dmagicdosa.search.rootArms=false`). 한 반감 라운드의 팔들은 같은 딜(숨은 카드)로 비교한다
  (common deals, 12-13 결정, 끄기 `-Dmagicdosa.search.commonDeals=false`). 게이트·평가는 Gumbel 노이즈 끔,
  자가 대국은 `-Dmagicdosa.search.gumbelNoise=true`. UCB1은 비교용 스위치.
- 사전확률은 정책 헤드(`search.prior=policy`)에 균등 혼합 0.2, 루트 Q 정규화 바닥 `qFloor` 0.05(12-05, 12-13부터 모든 탐색 실행).
  턴 안 트리 출구는 정책 헤드로 턴 끝까지 두고 평가한다(턴 플레이아웃, 12-05 F4 수정). 플레이아웃은 임시 보조 장치로,
  학습하면서 끈다(12-14: 끈 쪽 같은 시간·같은 예산 h2h 모두 실패). 1요청·2요청 상한도 같은 시간 h2h에서 실패했지만(이젯 미러),
  4단계 1세대 자가 대국은 판 수를 늘리려고 1요청 상한(`setup-v8.sh <build> 1`)으로 둔다(12-15 사용자 결정; 중간 점검에서 야그모스
  콤보 마무리·이긴 국면 전환을 확인). 새 2라운드(e12-gen1b)부터 상한은
  스택이 빌 때까지 기다렸다 끊는다(`-Dmagicdosa.search.turnPlayoutCutQuiet=true`, 12-15 사용자 결정; 해결 도중 평가가 빈 보드
  Solitude 같은 헛수를 만들었다). 보조 장치는 세대마다 다시 잰다.
- 구현 메모는 `docs/search.md`, 성능은 `docs/search-perf.md`, 신경망 추론은 `docs/inference.md`.
- 실행: `--policy search --budget-per-candidate 12 --budget-multiplier 1|2|4`(예산은 시뮬레이션 수, 시간 아님).
- 지평선(다음 턴 시작)은 실행 속도를 위한 임시 설정이다(2026-11-26 사용자 결정). 플레이 성능을 해치므로 영구 정책으로
  삼지 않고 나중에 해제한다. 이 설정을 전제로 한 설계·코드를 늘리지 않는다.
- 리프 모델이 있으면 모든 리프(트리 출구와 지평선)를 가치망이 평가한다(2026-11-28 사용자 결정, protocol 16
  `LEAF_EVALUATION_NETWORK`). Forge 정적·전투 점수는 모델 없는 실행(롤아웃 정책, 테스트)에만 남는다.
- 게이트는 SPRT로 멈춘다(매치 단위, H0 .50 / H1 .60, α=β=.05, 상한 800판; `scripts/chain/sprt-gate.sh`). 새 게이트는
  안 쓴 시드 범위를 쓴다.

- **덱 (2026-12-01 확정):** 학습 덱은 이젯 프로우스(어그로), 아조리우스 컨트롤(컨트롤), 야그모스(콤보, Samwise Gamgee 콤보), 락도스 미드레인지 네 개다. 에스퍼 블링크와 브루드스케일은 학습에서 빠져 `decks/retired/`로 옮겼다(사유는 그 폴더의 README). 회귀 기준선(재현 하네스 등)은 연속성을 위해 `retired/EsperBlink.dck`를 계속 쓴다. 학습 일정은 그대로다(0세대는 이젯 미러).

**지금: 4단계, 네 덱 학습 1세대 (2026-12-14 시작).** 리그 `league-e12`, encoder 12 출발 모델, 10개 대진(미러 4 + 교차 6)
자가 대국 2,000판(1,000판 두 라운드, 첫 라운드 뒤 중간 학습 점검). 12-07(덱마다 Forge AI 상대 우위)·12-09(사람 같은 플레이)
시작 조건은 세대마다 추적하는 지표로 바뀌었다. 플레이 실수(땅 없는 패 유지, 페치 색, 야그모스 콤보 등)는 손 규칙으로 막지 않고
학습으로 고친다(12-13). 퇴화 방지 골격은 `docs/league.md`(승격은 SPRT 45% 대 55%), 경보 기본값 검토는 미결.

- 게이트(AllPairings)는 병렬로 돌린다. 재현 하네스와 로그 재연만 순차로 돌린다.
- **병렬은 JVM 하나에 여러 게임 (2026-11-29 결정, 11-11 "프로세스 단위" 대체):** Forge 전역 능력·트리거 ID 카운터와
  전역 `AiCache` 때문에 스레드 병렬 게임이 서로 간섭했다(`docs/upstream-candidates.md` 1번). 게임별 카운터·`AiCache`
  패치를 Forge 최신 master에 로컬 커밋으로 미리 적용한다(사용자 예외 허용, 업스트림 PR 제출 예정). 이 빌드(bb13cb2)는
  11-30에 `main`에 들어왔고, 이제 한 JVM에서 여러 게임을 스레드로 돌린다(8스레드 재현 차이 0, 메모리 절반 이하로 확인).
  옛 빌드(Forge 2.0.16, 패치 없음)를 쓰는 브랜치에서는 예전처럼 JVM 하나에 게임 하나, 병렬은 `--workers N`으로만 한다.
- **힙:** 그림자를 쓰는 실행은 메모리가 조합마다 크게 다르다(agent-core 힙 최고치 중앙값 약 0.9 GB, 최대 1.35 GB,
  2 GB에서 OOM 1건). fin4 그림자 게이트는 워커 5개 × 2 GB + agent-core 2 GB로 돌렸다. 이 PC의 한계는 RAM이 아니라
  커밋 한도(페이지 파일 2 GB)다. 탐색을 얹은 뒤 기본값을 다시 잰다.
- **재현 모드:** `-Dmagicdosa.reproducible=true`는 Forge AI 시간 제한을 꺼서 같은 시드면 같은 게임이 나오게 한다.
  게이트 기본 모드는 같은 시드라도 재현되지 않으므로, 판을 다시 만들거나 LiveReplay로 따라갈 실행은 재현 모드로 돌린다.
- **진단은 기존 로그부터:** 불일치는 ShadowCheck·LiveReplay로 기존 로그에서 원인을 찾고, 새 게임은 실제 게임을 바꾸는
  수정의 확인에만, 영향받는 조합만 재현 모드로 돌린다. 고친 묶음마다 상태 기반 시나리오 테스트(`ShadowScenarioTest`)를 남긴다.
- 엔진 거부는 0건이 목표다. 거부가 한 건이라도 나오면 어댑터 결함으로 본다(재요청은 안전망).

## 작업 규칙

- 사용자와는 한국어. 코드, 주석, 커밋 메시지는 영어.
- 커밋은 고친 것 하나(불일치 묶음 하나, 버그 하나)마다 따로 하고, 커밋하면 바로 푸시한다(2026-11-24). 기능 브랜치를
  `main`에 병합하는 것은 조율 세션이 한다(하위 세션은 병합하지 않는다). 충돌이 없고 전체 `mvn install`이 통과하며
  설계·버전 문제가 없는 병합은 묻지 않고 바로 하고, 그렇지 않으면 사용자에게 묻는다(2026-11-26).
- 새 결정 유형이나 메시지를 추가하면 proto와 버전을 함께 고친다.
- 변경 후에는 `mvn install`이 통과하는지 확인하고, Forge 동작에 닿는 변경이면 재현 하네스도 돌린다.
