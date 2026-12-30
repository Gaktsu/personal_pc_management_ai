# 2026-12-30

## 구현 기능

### 1. DB 기반 (core, application)

#### SQLite 연결: 외래 키 검사, 잠금 대기 5초, 커밋 실패 시 롤백

- SQLiteConfig 객체의 외래키 검사를 킴
    - SQLite는 기본적으로 외래키 검사를 켜두지 않아 연결할때마다 이를 켜야 한다 (외래키 검사할거면)
        - [관련 코드](../../core/src/main/java/com/aiagent/core/database/DatabaseConfiguration.java#31)
        - [테스트 코드 (모든 연결에 설정 적용)](../../core/src/test/java/com/aiagent/core/database/DatabaseConfigurationTest.java#25)
        - [테스트 코드 (잘못된 참조 차단)](../../application/src/test/java/com/aiagent/application/PcCleanupApplicationTest.java#44)

- 잠금 대기 5초
    - application, mcp-server 둘 다 db파일에 접근을 할 수 있음, 한 프로세스가 쓰고 있으면 다른 프로세스의 접근을 막도록 함
        - [관련 코드](../../core/src/main/java/com/aiagent/core/database/DatabaseConfiguration.java#32)
        - [관련 코드](../../core/src/main/java/com/aiagent/core/database/DatabaseProperties.java#18)
        - [테스트 코드 (기본값 5초 적용)](../../core/src/test/java/com/aiagent/core/database/DatabaseConfigurationTest.java#25)
        - [테스트 코드 (설정한 시간만큼 대기)](../../core/src/test/java/com/aiagent/core/database/DatabaseConfigurationTest.java#39)

- 커밋 실패 시 롤백
    - Spring은 작업 중 예외가 나면 롤백하지만, 커밋 자체가 실패하면 기본 설정에서는 DB에 ROLLBACK을 보내지 않는다
    - SQLite는 다른 프로세스가 DB를 읽고 있으면 잠금 대기 시간이 지난 뒤 커밋이 실패할 수 있다 (SQLITE_BUSY)
    - 롤백하지 않으면 "저장 실패"로 처리했는데 실제로는 저장될 수 있다
        1. 커밋이 실패해도 트랜잭션은 끝나지 않고 남아 있음
        2. Spring이 연결을 정리하면서 자동 커밋을 다시 켬
        3. 이때 SQLite 드라이버가 남아 있던 트랜잭션을 커밋함
    - `rollback-on-commit-failure: true`로 설정하면 커밋 실패 직후 Spring이 롤백한다
        - [관련 코드 (application)](../../application/src/main/resources/application.yml#7)
        - [관련 코드 (mcp-server)](../../mcp-server/src/main/resources/application.yml#7)
        - [테스트 코드](../../application/src/test/java/com/aiagent/application/finalization/CommitFailureTest.java)

#### 앱 시작 시 테이블 자동 생성·업그레이드 (Flyway V1~V3)

- @SpringBootApplication 어노테이션을 통해 flyway를 비롯한 다른 것들을 Bean에 넣는다
    - flyway에 정의된 테이블을 생성, 갱신, 제거 등을 수행하게 된다
        - [관련 코드](../../application/src/main/java/com/aiagent/application/PcCleanupApplication.java#10)


#### 두 프로세스(application, mcp-server)가 같은 DB 파일 사용

- application 모듈에서는 flyway 마이그레이션 파일을 만드는 것을 수행
- core에서 db 파일의 위치를 알고 있으며, 두 프로세스 모두 core를 통해 db파일에 접근한다
    - [관련 코드](../../core/src/main/java/com/aiagent/core/database/DatabaseConfiguration.java#44)
    - [관련 코드](../../core/src/main/java/com/aiagent/core/database/DatabaseProperties.java#23)

### 2. 분석 요청 관리 (application)

#### 요청 생성, 진행 상태 변경, 취소 요청 기록

- [TASK] 해당 요청을 동기/비동기 중 어떻게 처리할지 확정하지 않음
- [관련 코드](../../application/src/main/java/com/aiagent/application/repository/RequestControlRepository.java)
- [테스트 코드 (요청 생성)](../../application/src/test/java/com/aiagent/application/repository/ApplicationRepositoryTest.java#71)
- [테스트 코드 (진행 상태 변경, 종료 후 변경 차단)](../../application/src/test/java/com/aiagent/application/repository/ApplicationRepositoryTest.java#81)
- [테스트 코드 (취소 요청 기록)](../../application/src/test/java/com/aiagent/application/repository/ApplicationRepositoryTest.java#98)
- [테스트 코드 (취소된 요청은 확정하지 않음)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#699)

#### 그룹화를 다시 할 때 세대 번호 증가

- 분석중에 같은 목적의 폴더들을 여러번 모아서 그룹화를 수행한다
    - 이 그룹화의 세대(generation)의 번호를 증가시킨다
- 그룹화를 무한히 반복하지 않도록 재그룹화 횟수를 제한시키기 위한 변수를 넣는다
    - [관련 코드](../../application/src/main/java/com/aiagent/application/repository/RequestControlRepository.java#115)
    - [테스트 코드 (증가 확인, 종료 후 증가 차단)](../../application/src/test/java/com/aiagent/application/repository/ApplicationRepositoryTest.java#81)

### 3. 분석 묶음 관리 (application)

#### 묶음 생성과 대상 배정 (묶음 분석, 그룹화, 재분석 단계 구분)
#### 시작·종료 상태와 실패 이유 기록

- [관련 코드](../../application/src/main/java/com/aiagent/application/repository/AnalysisBatchRepository.java)
- [테스트 코드 (묶음 생성, 시작·종료 상태)](../../application/src/test/java/com/aiagent/application/repository/ApplicationRepositoryTest.java#129)

### 4. 호출 예산 관리 (application, mcp-server)

#### 요청·단계·묶음·대상별 한도 설정과 사용량 조회
#### 예산 차감과 한도 초과 거부 (제출 저장과 자동 연결은 아직 없음)

- 한도를 설정하지 않게 되면 자율 에이전트가 도구를 반복적으로 호출할 가능성이 존재하므로 한도 설정을 함
- [관련 코드 (한도 설정)](../../application/src/main/java/com/aiagent/application/repository/RequestBudgetRepository.java#33)
- [관련 코드 (사용량 조회)](../../application/src/main/java/com/aiagent/application/repository/RequestBudgetRepository.java#46)
- [관련 코드 (예산 차감, 한도 초과 거부)](../../mcp-server/src/main/java/com/aiagent/mcpserver/repository/BudgetUsageRepository.java#37)
- [테스트 코드 (한도 설정)](../../application/src/test/java/com/aiagent/application/repository/ApplicationRepositoryTest.java#146)
- [테스트 코드 (예산 차감, 한도 초과 거부)](../../mcp-server/src/test/java/com/aiagent/mcpserver/repository/SubmissionRepositoryTest.java#322)

### 5. 수집 정보 저장·조회 (core)

#### 파일·폴더, 프로그램, 관찰값(용량·지문 등), 근거 저장
#### 요청에 허용된 대상과 관련 데이터만 조회하도록 제한 (확정 프로그램 정보와 경로로 찾는 확정 대상은 예외)

- [관련 코드 (파일·폴더 저장)](../../core/src/main/java/com/aiagent/core/repository/TargetRepository.java#36)
- [관련 코드 (파일·폴더 조회 제한)](../../core/src/main/java/com/aiagent/core/repository/TargetRepository.java#59)
- [관련 코드 (프로그램 저장)](../../core/src/main/java/com/aiagent/core/repository/ProgramRepository.java#33)
- [관련 코드 (프로그램 조회 제한)](../../core/src/main/java/com/aiagent/core/repository/ProgramRepository.java#47)
- [관련 코드 (파일·폴더 관찰값 저장)](../../core/src/main/java/com/aiagent/core/repository/ObservationRepository.java#31)
- [관련 코드 (프로그램 관찰값 저장)](../../core/src/main/java/com/aiagent/core/repository/ObservationRepository.java#72)
- [관련 코드 (근거 저장)](../../core/src/main/java/com/aiagent/core/repository/TempEvidenceRepository.java#40)
- [관련 코드 (확정 정보 조회 제한)](../../core/src/main/java/com/aiagent/core/repository/ConfirmedDataRepository.java#81)
- [관련 코드 (예외: 확정 프로그램 정보)](../../core/src/main/java/com/aiagent/core/repository/ConfirmedDataRepository.java#68)
- [관련 코드 (예외: 경로로 찾는 확정 대상)](../../core/src/main/java/com/aiagent/core/repository/TargetRepository.java#95)
- [테스트 코드 (파일·폴더 저장)](../../core/src/test/java/com/aiagent/core/repository/CoreRepositoryTest.java#66)
- [테스트 코드 (관찰값 저장)](../../core/src/test/java/com/aiagent/core/repository/CoreRepositoryTest.java#176)
- [테스트 코드 (다른 요청의 대상 접근 차단)](../../core/src/test/java/com/aiagent/core/repository/CoreRepositoryTest.java#78)
- [테스트 코드 (다른 요청의 프로그램 접근 차단)](../../core/src/test/java/com/aiagent/core/repository/CoreRepositoryTest.java#97)
- [테스트 코드 (확정 정보 조회 제한)](../../core/src/test/java/com/aiagent/core/repository/CoreRepositoryTest.java#111)
- [테스트 코드 (근거 저장, 조회 제한)](../../core/src/test/java/com/aiagent/core/repository/CoreRepositoryTest.java#212)

### 6. 대상별 진행 상태 관리 (core)

#### 요청에 허용된 대상 등록
#### 분석 상태, 실패 이유, 재분석 필요 여부 기록

- [관련 코드 (허용된 대상 등록)](../../core/src/main/java/com/aiagent/core/repository/RequestTargetRepository.java#35)
- [관련 코드 (분석 상태, 실패 이유)](../../core/src/main/java/com/aiagent/core/repository/RequestTargetRepository.java#98)
- [관련 코드 (재분석 필요 여부)](../../core/src/main/java/com/aiagent/core/repository/RequestTargetRepository.java#113)
- [테스트 코드 (허용된 대상 등록, 다른 요청의 대상 접근 차단)](../../core/src/test/java/com/aiagent/core/repository/CoreRepositoryTest.java#78)
- [테스트 코드 (분석 상태, 실패 이유, 재분석 필요 여부)](../../core/src/test/java/com/aiagent/core/repository/CoreRepositoryTest.java#233)

### 7. 분석 결과 제출 저장 (mcp-server)

#### 분석 결과, 대상 간 관계, 프로그램 그룹, 그룹화 완료 보고 저장

- 바로 확정하지 않고 임시 테이블(temp_*)에 먼저 저장한다
    - 검증을 통과한 것만 요청이 끝날 때 확정 테이블로 옮긴다 (9번)
- 같은 대상의 결과를 다시 제출하면 새로 추가하지 않고 기존 결과를 대체한다
- 이미 보고한 그룹이 바뀌면 그 완료 보고는 무효로 처리한다
    - [관련 코드 (분석 결과)](../../mcp-server/src/main/java/com/aiagent/mcpserver/repository/TempSubmissionRepository.java#65)
    - [관련 코드 (관계)](../../mcp-server/src/main/java/com/aiagent/mcpserver/repository/TempSubmissionRepository.java#107)
    - [관련 코드 (그룹)](../../mcp-server/src/main/java/com/aiagent/mcpserver/repository/TempSubmissionRepository.java#231)
    - [관련 코드 (완료 보고)](../../mcp-server/src/main/java/com/aiagent/mcpserver/repository/TempSubmissionRepository.java#283)
    - [테스트 코드 (다시 제출하면 결과 대체)](../../mcp-server/src/test/java/com/aiagent/mcpserver/repository/SubmissionRepositoryTest.java#95)
    - [테스트 코드 (관계 저장)](../../mcp-server/src/test/java/com/aiagent/mcpserver/repository/SubmissionRepositoryTest.java#200)
    - [테스트 코드 (그룹 변경 시 완료 보고 무효화)](../../mcp-server/src/test/java/com/aiagent/mcpserver/repository/SubmissionRepositoryTest.java#304)

#### 같은 제출을 재시도해도 중복 저장하지 않음

- 제출을 저장할 때 제출 ID와 내용의 해시를 영수증(submission_receipt)으로 같이 남긴다
    - 제출 ID와 내용이 모두 같으면 저장하지 않고 이전 결과의 ID를 돌려준다
    - 제출 ID는 같은데 내용이 다르면 거부한다
        - [관련 코드](../../mcp-server/src/main/java/com/aiagent/mcpserver/repository/SubmissionRecorder.java#49)
        - [테스트 코드 (재시도)](../../mcp-server/src/test/java/com/aiagent/mcpserver/repository/SubmissionRepositoryTest.java#72)
        - [테스트 코드 (같은 ID로 다른 내용 제출)](../../mcp-server/src/test/java/com/aiagent/mcpserver/repository/SubmissionRepositoryTest.java#86)

#### 종료·취소된 요청의 새 제출 거부

- 저장하기 전에 쓰기 잠금을 먼저 얻고 요청이 열려 있는지 확인한다
    - 잠금을 얻지 않으면 상태를 확인한 직후에 다른 프로세스가 요청을 취소할 수 있음
- 이미 저장된 제출의 재시도는 새 제출이 아니므로 취소된 뒤에도 이전 결과를 돌려준다
    - [관련 코드 (상태 확인)](../../mcp-server/src/main/java/com/aiagent/mcpserver/repository/SubmissionRecorder.java#110)
    - [관련 코드 (쓰기 잠금)](../../mcp-server/src/main/java/com/aiagent/mcpserver/repository/SubmissionRecorder.java#97)
    - [테스트 코드 (취소된 요청)](../../mcp-server/src/test/java/com/aiagent/mcpserver/repository/SubmissionRepositoryTest.java#110)
    - [테스트 코드 (종료된 요청)](../../mcp-server/src/test/java/com/aiagent/mcpserver/repository/SubmissionRepositoryTest.java#121)
    - [테스트 코드 (제출이 끝날 때까지 취소가 대기)](../../mcp-server/src/test/java/com/aiagent/mcpserver/repository/SubmissionRepositoryTest.java#130)

#### 관계가 바뀌면 의존한 결과·그룹을 재검토로 표시

- 관계를 근거로 삼은 판단은 그 관계가 바뀌면 더 이상 믿을 수 없다
- 관계 → 근거 → 다른 관계처럼 이어질 수 있으므로 끝까지 따라가며 표시한다
- 내용이 그대로인 관계를 다시 제출하면 표시하지 않는다
    - [관련 코드](../../mcp-server/src/main/java/com/aiagent/mcpserver/repository/TempSubmissionRepository.java#173)
    - [테스트 코드 (이어진 결과·그룹까지 표시)](../../mcp-server/src/test/java/com/aiagent/mcpserver/repository/SubmissionRepositoryTest.java#216)
    - [테스트 코드 (새 세대에서 관계 대체)](../../mcp-server/src/test/java/com/aiagent/mcpserver/repository/SubmissionRepositoryTest.java#229)

### 8. 제출 검토 상태 관리 (application)

#### 분석 결과, 관계, 그룹의 검토 상태 변경
#### 그룹화 완료 보고의 검증 상태 변경

- 제출은 mcp-server가 저장하고, 검토 상태는 application이 바꾼다
    - 제출된 내용은 수정하지 않고 상태만 바꾼다
- 다른 요청의 제출은 상태를 바꿀 수 없다
- [TASK] 상태를 바꾸는 함수만 있고, 이 함수를 호출하는 검토 기능은 아직 없음
- [관련 코드 (분석 결과)](../../application/src/main/java/com/aiagent/application/repository/SubmissionReviewRepository.java#30)
- [관련 코드 (관계)](../../application/src/main/java/com/aiagent/application/repository/SubmissionReviewRepository.java#44)
- [관련 코드 (그룹)](../../application/src/main/java/com/aiagent/application/repository/SubmissionReviewRepository.java#58)
- [관련 코드 (완료 보고)](../../application/src/main/java/com/aiagent/application/repository/SubmissionReviewRepository.java#72)
- [테스트 코드 (상태 변경, 다른 요청의 제출 변경 차단)](../../application/src/test/java/com/aiagent/application/repository/ApplicationRepositoryTest.java#335)

### 9. 요청 종료 처리 (application)

- 임시 테이블(temp_*)에 모아 둔 제출을 검증해서 확정 테이블로 옮기고 요청을 끝내는 단계
- 클래스별 역할
    - FinalizationService: 완료·취소·실패의 시작점, 트랜잭션 관리
    - FinalizationPlanner: 무엇을 확정하고 제외할지 계획만 세움 (DB를 변경하지 않음)
    - FinalizationApplier: 계획대로 DB에 반영
- 다른 트랜잭션 안에서는 호출할 수 없다
    - 바깥 트랜잭션에 합쳐지면 종료 기록과 확정을 따로 커밋할 수 없고, 저장에 성공했는지도 확인할 수 없음
        - [관련 코드](../../application/src/main/java/com/aiagent/application/finalization/FinalizationService.java#174)
        - [테스트 코드](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#734)

#### 완료: 검증된 결과만 확정하고, 정상 완료와 일부 완료를 구분

- 트랜잭션 2개로 나누어 처리한다
    1. 첫 번째 트랜잭션: 쓰기 잠금 → 요청의 데이터 조회 → 요청을 종료(ENDED)로 변경 → 반영 계획 생성
        - 이미 취소 요청된 요청이면 확정하지 않고 취소로 처리함
        - 커밋되면 이후의 새 제출은 거부됨
    2. 두 번째 트랜잭션: 쓰기 잠금 → 계획을 다시 만들어 처음 계획과 비교 → 확정 데이터에 반영 → 임시 데이터와 요청 삭제
        - 계획이 다르면 그사이 데이터가 바뀐 것이므로 저장하지 않음
- 종료를 먼저 커밋하는 이유: 두 번째 트랜잭션이 실패해도 종료 상태가 남아 새 제출을 계속 막을 수 있음
    - [관련 코드 (완료 처리)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationService.java#64)
    - [관련 코드 (잠금 후 조회)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationService.java#156)
    - [관련 코드 (계획 생성)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#94)
    - [테스트 코드 (정상 완료)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#33)
    - [테스트 코드 (계획 이후 변경되면 확정하지 않음)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#722)
    - [테스트 코드 (취소가 먼저 기록된 경우)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#699)

- 다음 중 하나라도 해당하면 일부 완료(PARTIALLY_COMPLETED)로 구분한다
    - 전체 분석 한도에 도달함
    - 그룹화를 끝내지 못함
    - 검증에서 제외된 결과가 있음
    - 탐색이나 분석을 끝내지 못한 대상이 있음
- 다음은 정상적으로 제외한 것이므로 일부 완료로 보지 않는다
    - 묶음에 배정하지 않은 대상 (분석할 필요가 없었던 대상)
    - 분석하지 않은 시스템 보호 대상
    - 기존 근거를 다시 확인하지 못해 이전 판단을 유지한 경우 (PREVIOUS_KEPT)
- 일부 완료여도 검증을 통과한 결과는 확정한다
    - [관련 코드 (일부 완료 구분)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#705)
    - [관련 코드 (끝내지 못한 대상 확인)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#715)
    - [테스트 코드 (일부 완료)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#111)
    - [테스트 코드 (한도 도달)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#132)
    - [테스트 코드 (정상 제외와 미완료 구분)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#142)

- 그룹은 그룹화 완료 보고와 실제 제출된 그룹이 서로 맞을 때만 확정한다
    - 예: 보고에 분석한 대상이 빠져 있으면 그룹화 미완료로 처리함
    - 이번에 검토하지 않은 기존 그룹 구성원은 지우지 않고 유지함
        - [관련 코드 (보고와 그룹 대조)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#517)
        - [테스트 코드 (맞지 않는 보고)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#493)
        - [테스트 코드 (기존 구성원 유지)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#449)

#### 취소·실패: 기존 확정 정보는 그대로 두고 임시 데이터만 정리

- 취소(cancel)는 사용자가 중단한 경우, 실패(fail)는 분석을 계속할 수 없는 오류가 난 경우
- 트랜잭션 2개로 나누어 처리한다
    1. 쓰기 잠금 → 요청을 종료로 변경 → 그때까지 확보한 결과로 화면용 데이터 생성
    2. 임시 데이터와 요청 삭제
        - 삭제에 실패해도 화면용 데이터는 그대로 돌려주고, 나중에 다시 호출해 정리할 수 있음
- 요청 하나는 완료, 취소, 실패 중 하나로만 끝난다
    - 예: 완료 처리가 시작되는 순간 사용자가 취소를 눌러도, 먼저 종료를 기록한 쪽만 진행하고 늦은 쪽은 예외로 끝남

- 예외: 완료 처리 중 저장에 실패한 요청은 실패(fail)로 바꿔서 정리한다
    - COMPLETE는 저장까지 성공했다는 뜻이 아니라, 완료 처리를 시작하면서 요청을 종료했다는 뜻임
        1. complete가 요청을 COMPLETE로 종료하고 커밋함
        2. 결과 저장에 실패해 롤백됨 (확정 데이터는 이전 그대로, 임시 데이터는 남아 있음)
        3. fail을 호출하면 COMPLETE를 FAIL로 바꾸고 임시 데이터와 요청을 삭제함
    - fail은 저장을 다시 시도하지 않으므로 이번 분석 결과는 사라짐 (필요하면 다시 분석해야 함)
    - [TASK] 저장에 실패했을 때 fail을 자동으로 호출하는 기능은 아직 없음

- 취소했지만 임시 데이터 삭제에 실패한 요청은 취소(cancel)를 다시 호출해 정리한다
    - fail로 정리하면 사용자가 취소한 작업이 오류로 실패했다고 표시되므로 막아 둠

- 관련 코드와 테스트
    - [관련 코드 (취소)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationService.java#108)
    - [관련 코드 (실패)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationService.java#132)
    - [관련 코드 (종료 종류별 허용 조건)](../../application/src/main/java/com/aiagent/application/repository/RequestControlRepository.java#75)
    - [관련 코드 (정리)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationService.java#145)
    - [관련 코드 (임시 데이터 삭제)](../../application/src/main/java/com/aiagent/application/repository/RequestCleanupRepository.java#35)
    - [테스트 코드 (취소)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#528)
    - [테스트 코드 (실패)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#544)
    - [테스트 코드 (동시 호출)](../../application/src/test/java/com/aiagent/application/finalization/TerminationRaceTest.java#122)
    - [테스트 코드 (실패가 완료를 넘겨받음)](../../application/src/test/java/com/aiagent/application/finalization/TerminationRaceTest.java#30)
    - [테스트 코드 (취소는 취소로만 정리)](../../application/src/test/java/com/aiagent/application/finalization/TerminationRaceTest.java#73)

#### 지문, 근거, 순환 관계, 보호 대상을 검증하고 제외 이유를 제공

- 결과마다 아래 순서로 검사하고, 처음 걸린 이유 하나를 기록한다
    1. 재검토나 재분석이 필요함 (REVIEW_REQUIRED)
    2. 분석을 완료하지 못함 (ANALYSIS_INCOMPLETE)
    3. 대상이 삭제됨 (FINGERPRINT_MISMATCH)
    4. 탐색에 실패해 현재 상태를 알 수 없음 (OBSERVATION_INCOMPLETE)
    5. 같은 경로의 기존 대상이 남아 있음 (PATH_CONFLICT)
    6. 용도, 확인된 사실, 분석 범위 중 빈 항목이 있음 (INVALID_CONTENT)
    7. 보호 대상임 (PROTECTION_POLICY)
    8. 분석할 때와 현재의 지문이 다름 (FINGERPRINT_MISMATCH)
    9. 근거가 없거나 유효하지 않음 (EVIDENCE_INVALID)
    10. 보류 판단인데 기존 판단의 근거를 다시 확인하지 못함 → 이전 판단 유지 (PREVIOUS_KEPT)
        - [관련 코드 (검증 순서)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#404)
        - [관련 코드 (제외 이유 종류)](../../application/src/main/java/com/aiagent/application/finalization/ExclusionReason.java)
        - [테스트 코드 (제외 이유)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#229)

- 지문: 파일이 바뀌었는지 비교하기 위한 해시값
    - 전체(metadata), 직속 항목(direct), 관찰 범위(coverage) 3가지가 모두 같아야 함
        - [관련 코드](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#444)

- 근거: 결과에 연결된 근거가 하나 이상 있고, 모두 유효해야 한다
    - 근거를 수집할 때의 출처 지문과 현재 지문이 다르면 유효하지 않음
    - 수집할 때의 지문을 모르면 확인할 수 없으므로 유효하지 않은 것으로 봄
        - [관련 코드 (임시 근거)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#294)
        - [관련 코드 (확정 근거)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#319)
        - [테스트 코드 (출처 변경)](../../application/src/test/java/com/aiagent/application/finalization/EvidenceValidityTest.java#18)
        - [테스트 코드 (지문을 모르는 경우)](../../application/src/test/java/com/aiagent/application/finalization/EvidenceValidityTest.java#30)

- 순환 관계: 관계의 근거를 따라갔을 때 자기 자신이 나오면 근거로 인정하지 않는다
    - 예: A의 근거가 B이고 B의 근거가 다시 A이면, 실제 근거 없이 서로를 근거로 삼은 것임
        - [관련 코드](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#353)
        - [테스트 코드](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#95)

- 보호 대상: 시스템 보호 대상(PROTECTED)의 판단은 모두 제외한다
    - 보호 여부를 모르면(UNKNOWN) 정리 가능하다는 판단만 제외함

#### 변경·삭제된 대상을 반영하고, 영향받은 기존 판단을 재검토로 표시

- 삭제: 대상과 하위 대상을 모두 삭제한다
    - 삭제되었다는 폴더 안에서 존재하는 파일이 확인되면 관찰이 모순되므로 삭제하지 않음
    - 탐색에 실패한 대상은 삭제된 것으로 보지 않고 기존 정보를 유지함
        - [관련 코드 (삭제 확인)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#152)
        - [테스트 코드 (같은 경로의 파일로 교체)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#350)
        - [테스트 코드 (모순되는 삭제)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#387)
        - [테스트 코드 (탐색 실패)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#165)

- 변경: 바뀐 대상이나 프로그램을 출처로 한 근거를 찾고, 그 근거를 사용하는 관계까지 계속 따라간다
    - 찾은 근거를 사용하는 기존 판단과 그룹은 재검토로 표시함
        - [관련 코드 (변경된 근거 찾기)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#216)
        - [관련 코드 (이어진 근거와 관계 찾기)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#264)
        - [테스트 코드 (프로그램 설치 정보 변경)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#330)

- 이번에 새로 확정하지 않은 기존 판단은 상태를 다시 정한다
    - 대상도 근거도 그대로임: 유효한 상태를 유지하고 검토 시각과 지문만 갱신
    - 대상이나 근거가 바뀌었거나 이번 분석에 실패함: 재검토 필요 (NEEDS_REVIEW)
    - 대상은 그대로지만 근거를 다시 확인하지 못함: 근거 미확인 (EVIDENCE_UNVERIFIED)
    - 이미 재검토 필요 상태였음: 다시 분석하기 전까지 그대로 유지
        - [관련 코드 (기존 판단 확인)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#457)
        - [테스트 코드 (변경된 대상)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#193)

- DB에는 다음 순서로 반영한다
    1. 영향받은 기존 근거, 관계, 판단, 그룹의 상태 변경
    2. 삭제된 대상을 삭제 예정(RETIRING)으로 변경 (같은 경로의 새 대상을 확정할 수 있도록)
    3. 새 대상과 프로그램을 임시(PROVISIONAL)에서 확정(CONFIRMED)으로 변경
    4. 삭제된 대상의 판단, 관계, 그룹 연결 삭제
    5. 메타데이터, 판단, 그룹 저장 (여기에 사용한 근거와 관계만 함께 저장)
    6. 임시 데이터, 삭제 예정 대상, 사용하지 않는 근거와 관계, 요청 삭제
        - [관련 코드](../../application/src/main/java/com/aiagent/application/finalization/FinalizationApplier.java#62)
        - [테스트 코드 (사용한 근거만 저장)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#75)

#### 예상 확보 용량 계산

- 폴더와 그 안의 파일이 모두 정리 후보이면 용량이 두 번 더해질 수 있다
    - 폴더 용량에서 하위 판단 대상의 용량을 뺀 뒤, 같은 판단끼리만 더함
    - 예: 10GB 폴더(후보) 안에 3GB 파일이 있을 때
        - 파일도 후보이면 7GB + 3GB = 10GB
        - 파일이 보류이면 7GB
- 정리 후보와 프로그램을 제거해야만 정리할 수 있는 대상은 합계를 따로 구한다
- 용량을 모르는 대상이 있으면 0으로 보지 않고 합계가 불완전하다(incomplete)고 표시한다
    - [관련 코드 (대상 하나)](../../application/src/main/java/com/aiagent/application/finalization/ReclaimableCalculator.java#63)
    - [관련 코드 (하위 용량 빼기)](../../application/src/main/java/com/aiagent/application/finalization/ReclaimableCalculator.java#101)
    - [관련 코드 (전체 합계)](../../application/src/main/java/com/aiagent/application/finalization/ReclaimableCalculator.java#78)
    - [테스트 코드 (중복 제외)](../../application/src/test/java/com/aiagent/application/finalization/ReclaimableCalculatorTest.java#18)
    - [테스트 코드 (비후보·보류 제외)](../../application/src/test/java/com/aiagent/application/finalization/ReclaimableCalculatorTest.java#27)
    - [테스트 코드 (프로그램 제거 용량 분리)](../../application/src/test/java/com/aiagent/application/finalization/ReclaimableCalculatorTest.java#38)
    - [테스트 코드 (모르는 용량)](../../application/src/test/java/com/aiagent/application/finalization/ReclaimableCalculatorTest.java#47)

#### 저장에 실패하면 전체 롤백하고, 나중에 임시 데이터 정리 가능 (결과 저장 재시도는 불가)

- 확정과 임시 데이터 삭제를 한 트랜잭션에서 처리하므로 하나라도 실패하면 모두 취소된다
- 저장에 실패한 뒤의 상태
    - 확정 데이터: 이전 정보 그대로 유지
    - 임시 데이터: 삭제되지 않고 남아 있음
    - 요청: 종료 상태로 남아 있어 새 제출과 재완료가 모두 거부됨
    - 화면: 저장 실패(SAVE_FAILED)와 안내 문구를 표시할 데이터를 돌려줌
- 남은 임시 데이터는 실패 처리(fail)를 호출해 정리한다
- [TASK] 저장 재시도를 허용할지 확정하지 않음
- [관련 코드 (저장 실패 처리)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationService.java#64)
- [테스트 코드 (전체 롤백)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#574)
- [테스트 코드 (어느 테이블에서 실패해도 롤백)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#627)
- [테스트 코드 (실패 후 정리)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#663)

#### 화면에 표시할 결과 데이터 생성

- 임시 데이터를 삭제하면 다시 조회할 수 없으므로 삭제하기 전에 만들어 둔다
- 담는 내용
    - 종료 종류(정상 완료, 일부 완료, 사용자 중단, 오류)와 저장 성공 여부
    - 대상별 이번 판단, 이전 판단, 확정하지 않은 이유
    - 프로그램 그룹, 예상 확보 용량 합계
- 완료할 때는 저장에 성공했을 때와 실패했을 때의 결과를 미리 둘 다 만들어 둔다
    - 저장에 실패했는데 확정된 것처럼 표시하지 않기 위함
- 실제 화면은 아직 없고 화면에 전달할 데이터만 만든다
    - [관련 코드 (결과 생성)](../../application/src/main/java/com/aiagent/application/finalization/FinalizationPlanner.java#725)
    - [관련 코드 (결과 형식)](../../application/src/main/java/com/aiagent/application/finalization/RequestResultView.java)
    - [테스트 코드 (저장 실패 시 화면 표시)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#592)
    - [테스트 코드 (정리에 실패해도 결과 제공)](../../application/src/test/java/com/aiagent/application/finalization/FinalizationServiceTest.java#558)
