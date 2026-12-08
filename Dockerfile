# syntax=docker/dockerfile:1

FROM eclipse-temurin:17-jre AS runtime-base
WORKDIR /app
ENV SPRING_PROFILES_ACTIVE=prod
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/sadari.war"]

FROM node:24-alpine AS frontend-build
WORKDIR /workspace/src/main/frontend
COPY src/main/frontend/package*.json ./
RUN npm ci
COPY src/main/frontend ./
RUN npm run build

FROM eclipse-temurin:17-jdk AS backend-build
WORKDIR /workspace
COPY gradlew gradlew.bat settings.gradle build.gradle ./
COPY gradle ./gradle
COPY src ./src
COPY --from=frontend-build /workspace/src/main/frontend/dist ./src/main/resources/static
RUN chmod +x ./gradlew
RUN ./gradlew clean bootWar -PskipFrontendBuild=true -PfrontendInstallCommand=ci --no-daemon

# CI에서 검증한 WAR를 재사용하여 아키텍처별 소스 재빌드와 에뮬레이션 방지
FROM runtime-base AS ci-runtime
COPY sadari.war /app/sadari.war

# 직접 Docker 빌드 시 기존 소스 빌드 경로를 기본 대상으로 유지
FROM runtime-base AS runtime
COPY --from=backend-build /workspace/build/libs/*.war /app/sadari.war
