# MassFlux-Gateway

[![Java](https://img.shields.io/badge/Java_17-ED8B00?style=flat&logo=openjdk&logoColor=white)]()
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-6DB33F?style=flat&logo=spring-boot&logoColor=white)]()
[![Netty](https://img.shields.io/badge/Netty-007ACC?style=flat&logo=netty&logoColor=white)]()
[![Docker](https://img.shields.io/badge/Docker-2496ED?style=flat&logo=docker&logoColor=white)]()
[![Kubernetes](https://img.shields.io/badge/Kubernetes-326CE5?style=flat&logo=kubernetes&logoColor=white)]()
[![GitHub Actions](https://img.shields.io/badge/GitHub_Actions-2088FF?style=flat&logo=github-actions&logoColor=white)]()

현장 계측기의 C# 수신 프로그램을 운영하며 경험한 배포 환경 제약과 TCP 처리 문제를 바탕으로 만든 Java 17 / Netty 게이트웨이입니다. Windows 전용 UI에서 통신 처리를 분리하고, 고정 길이 계측 데이터를 HTTP API로 전달합니다.

## C# 구현과의 실측 비교

**TCP 4건 묶음 입력에서 MassFlux의 HTTP 전송을 단건에서 최대 32건 배치로 변경하자 처리량이 50,414 → 242,136건/초(4.80배), P95 지연이 3.405 → 0.503ms로 개선됐습니다.** 수신 API가 배열을 지원해야 하며 C# 대비 배수가 아닙니다.

| TCP 쓰기 | 구현 | 검증 성공 / 입력 (5회 합계) | 유효 건/초 | P95 | P99 |
|---|---|---:|---:|---:|---:|
| 1건 | C# SimpleIoT | 163,840 / 163,840 | 71,856 | 0.600 ms | 0.726 ms |
| 1건 | MassFlux 단건 | 163,840 / 163,840 | 34,928 | 1.131 ms | 1.417 ms |
| 1건 | MassFlux 배치 | 163,840 / 163,840 | 63,256 | 0.526 ms | 0.633 ms |
| 4건 | C# SimpleIoT | 40,960 / 163,840 | 비교 제외 | - | - |
| 4건 | MassFlux 단건 | 163,840 / 163,840 | 50,414 | 3.405 ms | 3.877 ms |
| 4건 | MassFlux 배치 | 163,840 / 163,840 | 242,136 | 0.503 ms | 0.627 ms |

Windows 로컬 TCP 연결 32개, 모의 HTTP 수신까지 측정한 5회 중앙값입니다. TCP 1건 입력에서는 C# 처리량이 가장 높았습니다. 4건 입력에서는 C#이 25%만 전달해 속도 비교에서 제외했습니다. TCP 쓰기 크기와 HTTP 배치 크기는 독립적인 조건입니다. 최대 연결 수나 장시간 지속 처리량을 의미하지 않습니다.

비교 대상은 [SimpleIoT.Gateway의 C# 수신 엔진](https://github.com/gkdl7370/SimpleIoT.Gateway/blob/bef5412b51bc42fa7b014ff85e07a6e67753a34e/Core/GatewayEngine.cs)입니다. 현장 WinForms 운영 시스템이나 언어 자체의 성능 비교가 아닙니다. 이전 README의 1만 연결·처리량 3배·이미지 크기 등은 이번 측정으로 검증되지 않아 결과에서 제외했습니다.

[측정 방법 및 재현 절차](benchmark/README.md) · [30회 측정 원본](benchmark/batch-results.csv) · [이전 단건 시험](benchmark/results.csv) · [검증 노트](docs/verification.md)

## 통신 구조와 설계 판단

1. **TCP 경계 복원**: TCP 한 번의 읽기는 한 메시지를 보장하지 않습니다. 비교 대상은 수신 콜백당 한 건을 해석합니다. MassFlux는 FixedLengthFrameDecoder로 분할된 입력은 누적하고 병합된 입력은 40바이트씩 분리합니다. 이 예제는 연결 시작부터 정렬된 고정 길이 규격만 지원합니다. 다른 길이·바이트 유실 후 재동기화·체크섬은 지원하지 않습니다.
2. **연결과 처리 분리**: Netty Boss는 연결 수락, Worker는 채널 I/O를 담당합니다. STX(0x02)를 확인하고 ByteBuf에서 장비 ID와 Little Endian X·Y·Z를 직접 읽고 finally에서 참조를 반환합니다. 장비 매핑은 device-inventory.csv로 분리했습니다.
3. **전송**: 기본 gateway.batch-size=1은 /api/telemetry에 객체를 전송합니다. 2~512로 설정하면 /api/telemetry/batch에 배열을 전송합니다. 첫 항목을 꺼낸 후 gateway.batch-wait-ms(기본 2ms) 또는 건수 도달 시 전송합니다. 2xx는 전체 성공으로 간주합니다. 부분 실패 응답은 지원하지 않습니다.
4. **부하 제어**: 전용 HTTP 풀과 동시 요청 한도(gateway.max-in-flight, 기본 256)를 맞췄습니다. 큐 3,072건부터 입력 채널의 자동 읽기를 중단하고 1,024건 이하에서 재개합니다. 이미 읽은 데이터로 큐가 4,096건을 넘으면 초과 건은 거절하고 로그를 남깁니다. 메모리 큐는 재시작 시 보존되지 않습니다.
5. **실패 처리**: 시도당 3초, HTTP 429·503만 2초 간격 최대 3회 재시도합니다. 타임아웃은 자동 재시도하지 않습니다. 최종 실패 요청은 gateway.failures(기본 failed-telemetry)에 JSON으로 보관합니다. 운영자는 접수 여부 확인 후 미접수 건만 저장된 path에 body로 재전송합니다. 자동 중복 방지는 없습니다. 접근 제한된 영속 볼륨, 용량 감시와 보존 정책이 필요합니다. 디스크 오류는 로그로 남습니다.

## 빌드와 배포

GitHub Actions에서 Maven 검증 후 Docker 이미지를 빌드하고 레지스트리에 게시합니다. Dockerfile은 JDK 빌드와 JRE 실행 단계를 분리합니다. Kubernetes 설정은 Deployment, Service, CPU 목표 30%의 HPA(2~5개)를 포함합니다. 클러스터 배포는 별도입니다.

## Kubernetes로 실행

```bash
# 1. minikube 클러스터 시작
minikube start --driver=docker

# 2. 이미지 빌드 및 로드
docker build -t massflux-gateway:latest .
minikube image load massflux-gateway:latest

# 3. 배포
kubectl apply -f k8s/deployment.yaml
kubectl apply -f k8s/service.yaml
kubectl apply -f k8s/hpa.yaml

# 4. 상태 확인
kubectl get pods
kubectl get hpa

# 5. 접속 URL 확인
minikube service massflux-gateway-svc --url
```

### HPA 동작 확인 (부하 테스트)

```bash
# 터미널 1: HPA 모니터링
kubectl get hpa -w

# 터미널 2: 부하 발생
kubectl run load-generator --image=busybox --restart=Never \
  -- /bin/sh -c "while true; do wget -q -O- http://massflux-gateway-svc:8080/actuator/health; done"

# 부하 제거
kubectl delete pod load-generator
```

---

## Docker로 실행

```bash
# Docker 빌드
docker build -t massflux-gateway .

# 실행 (8003: 데이터 수신, 8080: Spring Boot)
docker run -d \
  -p 8003:8003 \
  -p 8080:8080 \
  -e API_SERVER_URL=http://api-server.com \
  --name massflux-gateway \
  massflux-gateway
```

---

## 설정

`application.properties`에서 관리합니다.

```properties
gateway.port=8003
api.server.url=http://api-server.com
management.endpoints.web.exposure.include=health,info,metrics
management.endpoint.health.show-details=always
```

---
