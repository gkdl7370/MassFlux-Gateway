# MassFlux-Gateway

[![Java](https://img.shields.io/badge/Java_17-ED8B00?style=flat&logo=openjdk&logoColor=white)]()
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-6DB33F?style=flat&logo=spring-boot&logoColor=white)]()
[![Netty](https://img.shields.io/badge/Netty-007ACC?style=flat&logo=netty&logoColor=white)]()
[![Docker](https://img.shields.io/badge/Docker-2496ED?style=flat&logo=docker&logoColor=white)]()
[![Kubernetes](https://img.shields.io/badge/Kubernetes-326CE5?style=flat&logo=kubernetes&logoColor=white)]()
[![GitHub Actions](https://img.shields.io/badge/GitHub_Actions-2088FF?style=flat&logo=github-actions&logoColor=white)]()

현장 계측기의 C# 수신 프로그램을 운영하며 경험한 배포 환경 제약과 TCP 처리 문제를 바탕으로 만든 Java 17 / Netty 게이트웨이입니다. Windows 전용 UI에서 통신 처리를 분리하고, 고정 길이 계측 데이터를 HTTP API로 전달합니다.

## C# 구현과의 실측 비교

**같은 연결에서 4개 프레임을 한 번에 썼을 때 유효 전달률이 25%에서 100%로 개선됐습니다. 단건 전송 속도는 C#이 더 빨랐습니다.**

| TCP 쓰기 | 구현 | 검증 성공 / 입력 (5회 합계) | 유효 건/초 | P95 | P99 |
|---|---|---:|---:|---:|---:|
| 1건 | C# SimpleIoT | 163,840 / 163,840 | 69,405 | 0.619 ms | 0.775 ms |
| 1건 | MassFlux | 163,840 / 163,840 | 40,325 | 1.045 ms | 1.502 ms |
| 4건 | C# SimpleIoT | 40,960 / 163,840 | 비교 제외 | - | - |
| 4건 | MassFlux | 163,840 / 163,840 | 50,013 | 3.568 ms | 4.343 ms |

Windows 로컬 TCP 연결 32개, 모의 HTTP 수신까지 측정한 5회 중앙값입니다. 단건 처리량은 MassFlux가 약 42% 낮았습니다. 묶음 전송에서 C#은 일부만 전달해 속도를 직접 비교하지 않았습니다. 단건과 묶음은 동시 처리량이 다른 조건입니다.

비교 대상은 [SimpleIoT.Gateway의 C# 수신 엔진](https://github.com/gkdl7370/SimpleIoT.Gateway/blob/bef5412b51bc42fa7b014ff85e07a6e67753a34e/Core/GatewayEngine.cs)입니다. 현장 WinForms 운영 시스템이나 언어 자체의 성능 비교가 아닙니다. 이전 README의 1만 연결·처리량 3배·이미지 크기 등은 이번 측정으로 검증되지 않아 결과에서 제외했습니다.

[측정 방법 및 재현 절차](benchmark/README.md) · [20회 측정 원본](benchmark/results.csv) · [검증 노트](docs/verification.md)

## 통신 구조와 설계 판단

1. **TCP 경계 복원**: TCP 한 번의 읽기는 한 메시지를 보장하지 않습니다. 비교 대상은 수신 콜백당 한 건을 해석합니다. MassFlux는 FixedLengthFrameDecoder로 분할된 입력은 누적하고 병합된 입력은 40바이트씩 분리합니다. 이 예제는 연결 시작부터 정렬된 고정 길이 규격만 지원합니다. 다른 길이·바이트 유실 후 재동기화·체크섬은 지원하지 않습니다.
2. **연결과 처리 분리**: Netty Boss는 연결 수락, Worker는 채널 I/O를 담당합니다. STX(0x02)를 확인하고 ByteBuf에서 장비 ID와 Little Endian X·Y·Z를 직접 읽고 finally에서 참조를 반환합니다. 장비 매핑은 device-inventory.csv로 분리했습니다.
3. **후속 API 부하 제한**: WebClient 전송은 기본 256건 동시 실행(gateway.max-in-flight), 이후 4,096건까지 메모리 FIFO 대기입니다. 초과 시 폐기하고 오류를 기록합니다. 메모리 큐는 재시작 시 보존되지 않습니다.
4. **실패 처리**: 시도당 3초 제한, HTTP 429·503만 2초 간격으로 최대 3회 재시도합니다. 타임아웃은 실제 접수 여부가 불분명해 자동 재시도하지 않습니다. 최종 실패는 로그로 남기며 중복 방지와 영속 재처리는 별도 수신 시스템이 필요합니다.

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
