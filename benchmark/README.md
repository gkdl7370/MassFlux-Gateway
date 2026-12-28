# TCP → HTTP 전달 비교

현재 [30회 결과](batch-results.csv)는 CSharp → Netty(단건) → Batch(최대 32건, 2ms) 순입니다. CSV의 batch 열은 TCP 쓰기당 프레임 수입니다. 배치 수신부는 JSON 배열을 역직렬화한 뒤 단건과 같은 방식으로 각 원소를 검증합니다. 전송 건수는 HTTP 요청 수가 아닌 계측 레코드 수입니다. 이전 [20회 결과](results.csv)는 c9669c9에서 측정했습니다.

Windows, Ryzen 5 5600X, Java 21.0.10(17 타깃), .NET SDK 7.0.102 / 런타임 7.0.2, Release. 로컬 단일 호스트에서 C# 다음 Netty 순으로 실행했습니다. 두 런타임의 초기화·JIT, HTTP 클라이언트, JSON 필드, 로깅 비용은 서로 다릅니다. C#은 비동기 BeginReceive 구현입니다.

## 재현 (저장소 루트, PowerShell)

격리된 테스트 환경에서 18088과 18089 포트를 비워 두세요. 테스트 클라이언트와 HTTP 수신 주소는 루프백이지만 두 TCP 서버는 전체 인터페이스에 바인딩합니다. 실제 장비나 운영 API는 필요 없습니다.

```powershell
git clone https://github.com/gkdl7370/SimpleIoT.Gateway.git ../baseline
git -C ../baseline switch --detach bef5412b51bc42fa7b014ff85e07a6e67753a34e
./mvnw.cmd clean verify "-Dgateway.port=0" "-Dapi.server.url=http://127.0.0.1:18088"
$root = (Resolve-Path ../baseline).Path
dotnet build benchmark -c Release "-p:Baseline=$root"
./benchmark/bin/Release/net7.0/Bench.exe "$env:JAVA_HOME/bin/java.exe"
```

JAVA_HOME은 실제 JDK 실행 파일 경로를 사용합니다. C#은 원본 GatewayEngine, SocketState, DataParser, vo 모델을 직접 컴파일합니다. UI·기존 진입점 대신 테스트 진입점에서 빈 매핑과 로컬 URL을 주입합니다. Java도 미등록 장비를 사용합니다.

## 측정 규칙

- 엔진별 TCP 연결 32개를 유지합니다. 40바이트 프레임(메시지 01)의 X는 일련번호, Y는 그 음수입니다. 각 쓰기에 1건 또는 4건을 넣고 해당 묶음 첫 ID가 HTTP 수신부에 도착하면 그 연결의 다음 쓰기를 시작합니다. 고정 요청률이나 최대 연결 시험은 아닙니다.
- 각 조건 98,304건 예열 후 32,768건씩 5회 측정합니다. 회차 종료 후 500ms 추가 대기합니다. 첫 ID가 10초 안에 도착하지 않으면 실행을 중단합니다.
- 장비 ID와 X·Y가 일치한 고유 수신만 집계합니다. 전체 실행 중 중복 0건, 값 오류 0건입니다. HTTP 수신 이후 DB 저장, Z축, 응답 반환은 검증 범위가 아닙니다.
- PPS = 유효 수신 건수 / 회차 시작부터 마지막 유효 수신까지의 초. 지연은 프레임 준비 시각부터 HTTP JSON 역직렬화 후 검증 시각까지입니다. 회차별 백분위는 nearest rank, README 수치는 각 열의 5회 중앙값입니다. 미수신 건은 지연 계산에 포함하지 않습니다.
- 묶음 입력은 TCP 읽기 경계를 강제하지 않으므로 환경에 따라 수신율이 달라질 수 있습니다. C# 묶음 결과는 누락된 입력을 처리하지 않은 영향이 커서 속도 순위에 사용하지 않습니다. 수신율은 해당 시험에서 관찰한 값이며 무손실 보장이 아닙니다.
