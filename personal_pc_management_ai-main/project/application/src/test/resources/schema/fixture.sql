-- V1의 34개 테이블 모두에 행이 있는 상태. 요청 1이 정리 대상이고 요청 2는 다른 요청의 데이터이다.
INSERT INTO analysis_request (id, root_path, min_size_bytes, status, started_at, settings, grouping_revision, regroup_count) VALUES (1, 'C:\', 0, 'GROUPING', '2026-12-30T00:00:00Z', '{}', 0, 0);
INSERT INTO analysis_request (id, root_path, min_size_bytes, status, started_at, settings, grouping_revision, regroup_count) VALUES (2, 'D:\', 0, 'ANALYZING', '2026-12-30T00:00:00Z', '{}', 0, 0);

-- 1: 루트, 2: 캐시, 3: 교체될 기존 디렉토리, 4: 3의 하위 파일, 10: 3과 같은 경로의 신규 파일, 11: 미승격, 20: 요청 2 소유
INSERT INTO target (id, parent_id, name, type, registration_status, created_request_id, absolute_path) VALUES (1, NULL, 'C:', 'DIRECTORY', 'CONFIRMED', NULL, 'C:\');
INSERT INTO target (id, parent_id, name, type, registration_status, created_request_id, absolute_path) VALUES (2, 1, 'cache', 'DIRECTORY', 'CONFIRMED', NULL, 'C:\cache');
INSERT INTO target (id, parent_id, name, type, registration_status, created_request_id, absolute_path) VALUES (3, 1, 'old', 'DIRECTORY', 'CONFIRMED', NULL, 'C:\old');
INSERT INTO target (id, parent_id, name, type, registration_status, created_request_id, absolute_path) VALUES (4, 3, 'a.bin', 'FILE', 'CONFIRMED', NULL, 'C:\old\a.bin');
INSERT INTO target (id, parent_id, name, type, registration_status, created_request_id, absolute_path) VALUES (10, 1, 'old', 'FILE', 'PROVISIONAL', 1, 'C:\old');
INSERT INTO target (id, parent_id, name, type, registration_status, created_request_id, absolute_path) VALUES (11, 1, 'skipped', 'DIRECTORY', 'PROVISIONAL', 1, 'C:\skipped');
INSERT INTO target (id, parent_id, name, type, registration_status, created_request_id, absolute_path) VALUES (20, NULL, 'D:', 'DIRECTORY', 'PROVISIONAL', 2, 'D:\');

INSERT INTO program VALUES (1, 'App', NULL, 'CONFIRMED');
INSERT INTO program VALUES (2, 'NewApp', 1, 'PROVISIONAL');

INSERT INTO program_metadata (program_id, version, install_location, installation_status, collected_at) VALUES (1, '1.0', NULL, 'INSTALLED', '2026-12-01T00:00:00Z');
INSERT INTO target_metadata VALUES (2, NULL, 'GENERAL', '2026-12-01T00:00:00Z', 0, 'c', 'm', 100, 'd', 'COMPLETE');
INSERT INTO target_metadata VALUES (3, NULL, 'GENERAL', '2026-12-01T00:00:00Z', 0, 'c', 'm', 50, 'd', 'COMPLETE');
INSERT INTO relationship VALUES (1, 'OWNER:1|CACHE:2', 'example', 'r', 'VALID');
INSERT INTO evidence VALUES (1, 'METADATA', 'metadata:C:\old', 'x', 3, NULL, 'h', '2026-12-01T00:00:00Z', 'VALID', NULL);
INSERT INTO evidence VALUES (2, 'RELATIONSHIP', 'relationship:1', 'x', NULL, 1, 'h', '2026-12-01T00:00:00Z', 'VALID', 1);
INSERT INTO analysis_result VALUES (1, 2, 'p', 'CANDIDATE', 'f', 'i', 's', '2026-12-01T00:00:00Z', 'm', 'd', 'c', 'VALID', 'm', 'd', 'c', '2026-12-01T00:00:00Z', 100);
INSERT INTO analysis_result VALUES (2, 3, 'p', 'ON_HOLD', 'f', 'i', 's', '2026-12-01T00:00:00Z', 'm', 'd', 'c', 'VALID', 'm', 'd', 'c', '2026-12-01T00:00:00Z', NULL);
INSERT INTO analysis_evidence VALUES (1, 1), (1, 2), (2, 1);
INSERT INTO program_target VALUES (1, 2, 'r', 'VALID');
INSERT INTO program_target_role VALUES (1, 2, 'CACHE'), (1, 2, 'SHARED');
INSERT INTO program_target_evidence VALUES (1, 2, 2);
INSERT INTO relationship_target VALUES (1, 1, 'OWNER'), (1, 2, 'CACHE');
INSERT INTO relationship_evidence VALUES (1, 1);

INSERT INTO request_target VALUES (1, 2, 'INITIAL', 'COMPLETED', 0, NULL);
INSERT INTO request_target VALUES (1, 3, 'INITIAL', 'COMPLETED', 0, NULL);
INSERT INTO request_target VALUES (1, 10, 'INITIAL', 'COMPLETED', 0, NULL);
INSERT INTO request_target VALUES (1, 11, 'APPROVED_EXPANSION', 'NOT_ANALYZED', 1, 'limit');
INSERT INTO request_target VALUES (2, 20, 'INITIAL', 'PENDING', 0, NULL);
INSERT INTO request_budget VALUES (1, 'QUERY', 10, 1, 'REQUEST', '1');
INSERT INTO submission_receipt VALUES (1, 's1', 'submit_analysis_result', 'h', '1');
INSERT INTO analysis_batch VALUES (1, 1, 'BATCH_ANALYSIS', 0, 'SUCCEEDED', NULL, NULL, NULL);
INSERT INTO analysis_batch VALUES (2, 1, 'GROUPING', 0, 'RUNNING', NULL, NULL, NULL);
INSERT INTO analysis_batch VALUES (3, 2, 'BATCH_ANALYSIS', 0, 'RUNNING', NULL, NULL, NULL);
INSERT INTO analysis_batch_target VALUES (1, 1, 2), (1, 1, 10), (2, 3, 20);
INSERT INTO temp_target_metadata (request_id, target_id, modified_at, protection_status, collected_at, coverage_status, excluded_protected_count, coverage_hash, metadata_hash, size_bytes, direct_metadata_hash, scan_status, change_status) VALUES (1, 2, NULL, 'GENERAL', NULL, 'COMPLETE', 0, 'c', 'm', 100, 'd', 'SUCCESS', 'UNCHANGED');
INSERT INTO temp_target_metadata (request_id, target_id, modified_at, protection_status, collected_at, coverage_status, excluded_protected_count, coverage_hash, metadata_hash, size_bytes, direct_metadata_hash, scan_status, change_status) VALUES (1, 3, NULL, 'GENERAL', NULL, 'COMPLETE', 0, NULL, NULL, NULL, NULL, 'SUCCESS', 'DELETED_CONFIRMED');
INSERT INTO temp_target_metadata (request_id, target_id, modified_at, protection_status, collected_at, coverage_status, excluded_protected_count, coverage_hash, metadata_hash, size_bytes, direct_metadata_hash, scan_status, change_status) VALUES (1, 10, NULL, 'GENERAL', NULL, 'COMPLETE', 0, 'c', 'm', 70, 'd', 'SUCCESS', 'NEW_OBSERVATION');
INSERT INTO temp_program_observation (request_id, program_id, version, install_location, installation_status, collected_at) VALUES (1, 1, '1.1', NULL, 'INSTALLED', NULL), (1, 2, NULL, NULL, 'UNKNOWN', NULL);
INSERT INTO temp_analysis_result VALUES (1, 'p', 'CANDIDATE', 'f', 'i', 's', '2026-12-30T00:00:00Z', 'VALID', 'm', 'd', 'c', 70, 's1', 1, 1, 10);
INSERT INTO temp_relationship VALUES (1, 1, 'example', 'r', 0, 'VALID', 'k', 's2', 1);
INSERT INTO temp_relationship_target VALUES (1, 1, 2, 'OWNER'), (1, 1, 10, 'CACHE');
INSERT INTO temp_evidence (id, request_id, type, source, content, source_program_id, content_hash, collected_at, source_target_id, source_relationship_id, source_temp_relationship_id) VALUES (1, 1, 'METADATA', 's', 'c', 1, NULL, '2026-12-30T00:00:00Z', 10, NULL, NULL);
INSERT INTO temp_evidence (id, request_id, type, source, content, source_program_id, content_hash, collected_at, source_target_id, source_relationship_id, source_temp_relationship_id) VALUES (2, 1, 'RELATIONSHIP', 's', 'c', NULL, NULL, '2026-12-30T00:00:00Z', NULL, NULL, 1);
INSERT INTO temp_evidence (id, request_id, type, source, content, source_program_id, content_hash, collected_at, source_target_id, source_relationship_id, source_temp_relationship_id) VALUES (3, 2, 'METADATA', 's', 'c', NULL, NULL, '2026-12-30T00:00:00Z', 20, NULL, NULL);
INSERT INTO temp_analysis_evidence VALUES (1, NULL, 1, 1, 1), (2, 2, 1, 1, NULL);
INSERT INTO temp_relationship_evidence VALUES (1, NULL, 1, 1, 1), (2, 2, 1, 1, NULL);
INSERT INTO temp_group VALUES (1, 1, 1, 'r', 0, 'VALID', 's3', 2);
INSERT INTO temp_group_target VALUES (0, 1, 1, 2), (0, 1, 1, 10);
INSERT INTO temp_group_target_role VALUES (1, 1, 10, 'CACHE'), (1, 1, 10, 'SHARED');
INSERT INTO temp_group_evidence VALUES (1, NULL, 1, 1, 2), (2, 2, 1, 1, NULL);
INSERT INTO temp_grouping_report VALUES (1, 1, '2026-12-30T00:00:00Z', 0, 'SUCCEEDED', 's4', 2);
INSERT INTO temp_grouping_report_target VALUES (0, 1, 1, 2), (0, 1, 1, 10);
INSERT INTO temp_grouping_report_group VALUES (1, 1, 1);
