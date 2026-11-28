-- 운영은 ddl-auto=validate이므로 앱 배포 전에 적용한다.
-- 기존 계정의 인증 버전은 0으로 시작한다.
ALTER TABLE users ADD COLUMN auth_version BIGINT NOT NULL DEFAULT 0;
