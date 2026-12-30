# KMP3 — Multi-Campus Kindergarten & Education Group Management Platform Backend

[简体中文](./README.md) | **English**

A multi-tenant education operations management platform backend built with **Kotlin + Spring Boot 4 + DDD (Domain-Driven Design)**, tailored for multi-campus kindergartens, childcare centers, and education groups. Supports both **SaaS multi-tenant operations** and **self-hosted private deployment**.

> **Live Demo & Documentation**
>
> - **Online Demo (Admin Portal)**: [https://demo.doixiao.com/](https://demo.doixiao.com/) (Preloaded with "Starlight Education Group" demo data; one-click switching across 6 roles on the login page, no registration required)
> - **Mobile H5 Demo**: [https://h5-demo.doixiao.com/](https://h5-demo.doixiao.com/) (One-click demo login for Parent / Classroom Teacher / Campus Director; also available in [English](https://h5-td1000001.doixiao.com/) and [한국어](https://h5-td1000002.doixiao.com/))
> - **Product Website**: [https://www.doixiao.com/](https://www.doixiao.com/)
> - **Online User Guide**: [https://demo.doixiao.com/help/](https://demo.doixiao.com/help/)

---

## Project Origin

This project originally started in the **summer of 2014** as a personal startup venture. That venture ended long ago, and the sole real-world customer from back then is no longer around.

The original system went through two major iterations, both written in Java. The version you see here is a complete ground-up rewrite powered by AI: the backend switched to **Kotlin**—I wasn't actually familiar with Kotlin syntax and had never built a project with it before; virtually all frontend and backend code in these repositories was generated with AI assistance. Along the way I used **DeepSeek, Codex, and Gemini**—always picking their lowest-cost tiers and rotating to the next whenever a quota ran out, which turned out to be a fun tour of all the tools.

The reason I revisited this "dead" project is that I know its business domain inside out, making it an ideal real-world playground to practice building with AI.

---

## Core Modules

The system is organized into clean DDD bounded contexts (`bounded-contexts/`) covering end-to-end daily academics, staffing, enrollment, attendance, and billing workflows:

| Module | Directory | Core Capabilities |
| --- | --- | --- |
| **Platform & Tenant Management** | `bounded-contexts/platform-tenant` | Tenant onboarding workflow, automatic per-tenant database provisioning, tenant status & lifecycle management |
| **Identity & Access Control** | `bounded-contexts/identity-access` | Phone login, JWT dual-token & refresh rotation, multi-workspace switching, platform role templates & tenant custom roles (RBAC + campus data scope) |
| **Organization, Campus & Calendar** | `bounded-contexts/org-structure` | Group/HQ/campus hierarchy, school stage & academic term config, class opening/closing, national & campus two-tier calendars |
| **Staffing & Teaching** | `bounded-contexts/staffing` | Employee profiles, employment lifecycle, multi-campus grants, and class teaching assignments |
| **Admissions & Enrollment** | `bounded-contexts/enrollment` | Admission leads & follow-ups, student registration & deposits, student profiles, guardian contacts, class placement/transfer/history |
| **Attendance & Leave** | `bounded-contexts/attendance` | Daily class roll call, batch attendance recording, leave applications & approvals, automatic leave-to-attendance linkage |
| **Billing & Finance** | `bounded-contexts/billing` | Fee subjects & rate plans, monthly/batch billing, prepaid accounts & deposit offsets, receipts/refunds & fund movements |
| **Dictionary** | `bounded-contexts/dictionary` | Platform-level and tenant-level multilingual data dictionary management & caching |

---

## Architecture & Tech Stack

- **Tech Stack**: JDK 21 · Kotlin 2.3 · Spring Boot 4.1 · Spring Security · Spring Data JPA · Alibaba Druid · MySQL 8.0 · springdoc OpenAPI 3 · Gradle multi-module
- **Database-Level Multi-Tenant Isolation**: The platform database `kmp_platform` and per-tenant databases `kmp_tenant_<tenantId>` are physically isolated, keeping tenant data strictly separated for easy backup, migration, and compliance.
- **Modular Monolith + Architecture Guards**: Bounded contexts decouple via shared contracts, backed by ArchUnit architecture tests and build-time dependency rules to prevent domain erosion.
- **Transactional Outbox**: Cross-context domain events are persisted atomically with business state and delivered asynchronously for reliable eventual consistency.

### Directory Structure

```text
kmp3/
├── app/
│   └── kmp3-app/                # Executable Spring Boot composition root, config & platform/tenant init SQL
├── bounded-contexts/            # Business bounded contexts (tenant, identity, org, staffing, enrollment, attendance, billing, dictionary)
│   └── _contracts/              # Shared cross-context contracts & unified error codes
├── platform/                    # Platform foundations (domain base, multi-tenant persistence, outbox, web, architecture tests)
├── Dockerfile                   # Multi-stage production image build
└── build.gradle.kts             # Root Gradle build & dependency rules
```

---

## Quick Start

### Option 1: Run with Docker Image (Recommended)

Images are automatically built and published to GHCR (`linux/amd64`) via GitHub Actions:

```bash
# 1. Generate a JWT signing secret (>=32 bytes; required and must stay fixed across restarts)
export KMPC_IDENTITY_JWT_SECRET="$(openssl rand -base64 48)"

# 2. Start the backend container (requires an accessible MySQL 8.0 instance with DB/table creation privileges)
docker run -d --name kmp3-backend \
  -p 8080:8080 \
  -e DB_URL="jdbc:mysql://<mysql-host>:3306/kmp_platform?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true" \
  -e DB_USERNAME="<db-user>" \
  -e DB_PASSWORD="<db-password>" \
  -e KMPC_IDENTITY_JWT_SECRET="${KMPC_IDENTITY_JWT_SECRET}" \
  -e KMPC_CORS_ALLOWED_ORIGIN_PATTERNS="http://localhost:5999" \
  ghcr.io/penweizgx/kmp3:latest
```

Verify the service is healthy:

```bash
curl -fsS http://127.0.0.1:8080/actuator/health
# Expected output: {"groups":["liveness","readiness"],"status":"UP"}
```

> To deploy the full stack in one step (MySQL 8.0 + backend + admin frontend + user docs + Caddy automatic HTTPS), use Docker Compose together with the frontend repository.

### Option 2: Run Locally from Source

#### Prerequisites

- **JDK 21**
- **MySQL 8.0** (the application DB user must have read/write and database-creation privileges for `kmp_platform` and `kmp_tenant_*`)

#### Steps

```bash
# 1. Clone the repository
git clone https://github.com/penweizgx/kmp3.git
cd kmp3

# 2. Configure environment variables (never commit DB credentials or JWT secrets)
export DB_URL="jdbc:mysql://127.0.0.1:3306/kmp_platform?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"
export DB_USERNAME="kmp_app"
export DB_PASSWORD="your-db-password"
export KMPC_IDENTITY_JWT_SECRET="$(openssl rand -base64 48)"

# 3. Start the backend service (default port 8080)
./gradlew :app:kmp3-app:bootRun
```

To enable the local **Swagger / OpenAPI UI** (disabled by default in production):

```bash
./gradlew :app:kmp3-app:bootRun --args='--kmpc.api-docs.enabled=true'
# Open in browser: http://127.0.0.1:8080/swagger-ui/index.html
```

#### Build Executable JAR & Run Tests

```bash
# Build executable Fat JAR (output: app/kmp3-app/build/libs/kmp3-app-*.jar)
./gradlew :app:kmp3-app:bootJar

# Run full test suite & architecture guards (uses real MySQL; H2 in-memory DB is prohibited)
./gradlew clean build
```

---

## Common Environment Variables

| Variable | Required | Default | Description |
| --- | --- | --- | --- |
| `DB_URL` | Yes | Local MySQL | MySQL 8.0 JDBC connection URL |
| `DB_USERNAME` | Yes | - | Database username (needs privileges on platform and tenant databases) |
| `DB_PASSWORD` | Yes | - | Database password |
| `KMPC_IDENTITY_JWT_SECRET` | **Yes** | None (refuses to start if blank) | HS256 JWT signing secret, >=32 bytes (`openssl rand -base64 48`) |
| `KMPC_CORS_ALLOWED_ORIGIN_PATTERNS` | No | `*` | Allowed frontend origins for CORS; restrict to specific domains in production |
| `KMPC_API_DOCS_ENABLED` | No | `false` | Enable `/swagger-ui` and `/v3/api-docs` |
| `KMPC_IDENTITY_REVOCATION_STORE` | No | `in-memory` | Token revocation store; switch to `redis` for multi-instance deployments |
| `SPRING_PROFILES_ACTIVE` | No | Empty | Set to `demo` to activate demo config (`application-demo.yml`); never enable in production |

---

## Related Projects

| Repository | Description | Live URL |
| --- | --- | --- |
| [kmp-admin-vue](https://github.com/penweizgx/kmp-admin-vue) | Admin dashboard frontend | [https://demo.doixiao.com/](https://demo.doixiao.com/) |
| [kmp-mobile](https://github.com/penweizgx/kmp-mobile) | Mobile H5 / Mini-Program (Parent Portal & Mobile Attendance) | [https://h5-demo.doixiao.com/](https://h5-demo.doixiao.com/) |
| [kmp-help](https://github.com/penweizgx/kmp-help) | Online user documentation | [https://demo.doixiao.com/help/](https://demo.doixiao.com/help/) |
| [kmp-website](https://github.com/penweizgx/kmp-website) | Official product website | [https://www.doixiao.com/](https://www.doixiao.com/) |
