# KMP3 — 多校区幼儿园与教育集团管理平台后端

**简体中文** | [English](./README.en.md)

基于 **Kotlin + Spring Boot 4 + DDD（领域驱动设计）** 构建的多租户教育运营管理平台后端服务，面向多校区幼儿园、托育机构与教育集团，支持 **SaaS 多租户运营** 与 **私有化独立部署**。

> **在线体验与文档**
>
> - **在线演示环境（管理后台）**：[https://demo.doixiao.com/](https://demo.doixiao.com/)（内置「星辰教育集团」演示数据，登录页支持 6 种角色一键切换体验，无需注册）
> - **移动端 H5 演示环境**：[https://h5-demo.doixiao.com/](https://h5-demo.doixiao.com/)（支持家长 / 班级老师 / 校区管理员一键体验，另提供 [English](https://h5-td1000001.doixiao.com/) / [한국어](https://h5-td1000002.doixiao.com/) 多语言演示租户）
> - **产品官网**：[https://www.doixiao.com/](https://www.doixiao.com/)
> - **在线用户手册**：[https://demo.doixiao.com/help/](https://demo.doixiao.com/help/)

---

## 项目缘起

这个项目最早始于 **2014 年夏天**，是我个人的一段创业经历。那段创业早已结束，当初唯一的一个真实用户也已经不在了。

原始系统前后迭代过两个大版本，都是用 Java 写的。现在你看到的这一版，是借助 AI 的能力把全部代码从头重写了一遍：后端换成了 **Kotlin**——其实我自己并不熟悉 Kotlin 语法，之前也没用它写过项目，当前仓库里的全部前端和后端代码基本都是通过 AI 生成的。过程中陆续用过 **DeepSeek、Codex、Gemini**，选的都是各自最低费用的版本，一个额度用完了就换下一个，也算是把各家工具都尝了个鲜。

之所以再折腾一遍这个已经“死掉”的项目，是因为我对这套业务逻辑非常熟悉，正好借着 AI 时代，拿一个自己真正懂的真实业务场景来好好练练手。

---

## 核心功能模块

系统按领域驱动设计拆分为清晰的限界上下文（`bounded-contexts/`），覆盖教育机构日常教务、人员、学籍、考勤与财务全链路：

| 模块 | 目录 | 核心能力 |
| --- | --- | --- |
| **平台与租户管理** | `bounded-contexts/platform-tenant` | 租户开户引导、多租户独立数据库自动建库、租户状态与生命周期管理 |
| **身份认证与权限** | `bounded-contexts/identity-access` | 手机号登录、JWT 双令牌与刷新轮换、多工作区切换、平台角色模板与租户定制角色（RBAC + 校区数据范围） |
| **组织、校区与校历** | `bounded-contexts/org-structure` | 集团/总部/校区多级组织、学段与学期配置、班级开班/结班、国家与校区双层校历 |
| **教职工与任教** | `bounded-contexts/staffing` | 员工档案、在职管理、多校区授权与班级任教分配 |
| **招生与学籍管理** | `bounded-contexts/enrollment` | 招生线索预约与跟进、新生报名与诚意金、学生档案、监护人管理、分班/转班/就读轨迹 |
| **考勤与请假** | `bounded-contexts/attendance` | 班级每日点名、批量考勤登记、请假申请与审批、请假日期与考勤自动联动 |
| **收费与财务对账** | `bounded-contexts/billing` | 收费科目与费率标准、月度/批量计费、预收账户与诚意金抵扣、收退费单据与资金流水 |
| **数据字典** | `bounded-contexts/dictionary` | 平台级与租户级多语言数据字典维护与缓存 |

---

## 架构与技术栈

- **技术栈**：JDK 21 · Kotlin 2.3 · Spring Boot 4.1 · Spring Security · Spring Data JPA · Alibaba Druid · MySQL 8.0 · springdoc OpenAPI 3 · Gradle 多模块
- **数据库级多租户隔离**：平台库 `kmp_platform` 与每家租户独立库 `kmp_tenant_<tenantId>` 物理隔离，租户数据天然互不干扰，便于备份、迁移与合规。
- **模块化单体 + 架构守卫**：各业务上下文通过契约接口解耦，内置 ArchUnit 架构测试与构建期依赖禁令，防止领域层腐化。
- **事务性发件箱（Outbox）**：跨上下文领域事件与业务状态同事务落库，异步可靠投递，保障数据最终一致。

### 目录结构

```text
kmp3/
├── app/
│   └── kmp3-app/                # Spring Boot 可执行组合根、配置与平台/租户初始化 SQL
├── bounded-contexts/            # 业务限界上下文（租户、认证、组织、人员、学籍、考勤、收费、字典）
│   └── _contracts/              # 跨上下文共享契约与统一错误码
├── platform/                    # 平台技术基座（领域基类、多租户持久化、发件箱、Web、架构测试）
├── Dockerfile                   # 多阶段生产镜像构建文件
└── build.gradle.kts             # Gradle 根构建与依赖规则
```

---

## 快速开始

### 方式一：使用 Docker 镜像运行（推荐）

镜像已通过 GitHub Actions 自动构建并发布至 GHCR（`linux/amd64`）：

```bash
# 1. 生成 JWT 签名密钥（≥32 字节，必填且重启后需保持固定）
export KMPC_IDENTITY_JWT_SECRET="$(openssl rand -base64 48)"

# 2. 启动后端容器（需提前准备可访问的 MySQL 8.0 实例，且应用账号具备建库/建表权限）
docker run -d --name kmp3-backend \
  -p 8080:8080 \
  -e DB_URL="jdbc:mysql://<mysql-host>:3306/kmp_platform?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true" \
  -e DB_USERNAME="<db-user>" \
  -e DB_PASSWORD="<db-password>" \
  -e KMPC_IDENTITY_JWT_SECRET="${KMPC_IDENTITY_JWT_SECRET}" \
  -e KMPC_CORS_ALLOWED_ORIGIN_PATTERNS="http://localhost:5999" \
  ghcr.io/penweizgx/kmp3:latest
```

验证服务启动成功：

```bash
curl -fsS http://127.0.0.1:8080/actuator/health
# 预期返回：{"groups":["liveness","readiness"],"status":"UP"}
```

> 如需一键部署完整套件（MySQL 8.0 + 后端 + 管理后台 + 帮助文档 + Caddy 自动 HTTPS），可配合前端仓库使用 Docker Compose 编排启动。

### 方式二：源码本地启动

#### 前置条件

- **JDK 21**
- **MySQL 8.0**（应用账号需具备 `kmp_platform` 与 `kmp_tenant_*` 的读写和建库权限）

#### 启动步骤

```bash
# 1. 克隆仓库
git clone https://github.com/penweizgx/kmp3.git
cd kmp3

# 2. 配置环境变量（数据库与 JWT 密钥均通过环境变量注入，切勿写入代码库）
export DB_URL="jdbc:mysql://127.0.0.1:3306/kmp_platform?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"
export DB_USERNAME="kmp_app"
export DB_PASSWORD="your-db-password"
export KMPC_IDENTITY_JWT_SECRET="$(openssl rand -base64 48)"

# 3. 启动后端服务（默认端口 8080）
./gradlew :app:kmp3-app:bootRun
```

如需在本地查看 **Swagger / OpenAPI 调试台**（生产环境默认关闭）：

```bash
./gradlew :app:kmp3-app:bootRun --args='--kmpc.api-docs.enabled=true'
# 浏览器打开：http://127.0.0.1:8080/swagger-ui/index.html
```

#### 构建可执行 JAR 与运行测试

```bash
# 打可执行 Fat JAR（产物位于 app/kmp3-app/build/libs/kmp3-app-*.jar）
./gradlew :app:kmp3-app:bootJar

# 运行完整测试与架构守卫（需连接真实 MySQL，禁用 H2 内存库）
./gradlew clean build
```

---

## 常用环境变量说明

| 变量名 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `DB_URL` | 是 | 本机 MySQL | MySQL 8.0 JDBC 连接地址 |
| `DB_USERNAME` | 是 | - | 数据库用户名（需具备平台库与租户库权限） |
| `DB_PASSWORD` | 是 | - | 数据库密码 |
| `KMPC_IDENTITY_JWT_SECRET` | **是** | 无（留空拒绝启动） | HS256 JWT 签名密钥，≥32 字节（`openssl rand -base64 48`） |
| `KMPC_CORS_ALLOWED_ORIGIN_PATTERNS` | 否 | `*` | 允许跨域的前端来源，生产建议设为具体域名 |
| `KMPC_API_DOCS_ENABLED` | 否 | `false` | 是否开启 `/swagger-ui` 与 `/v3/api-docs` |
| `KMPC_IDENTITY_REVOCATION_STORE` | 否 | `in-memory` | 令牌吊销存储，多实例部署时切为 `redis` |
| `SPRING_PROFILES_ACTIVE` | 否 | 空 | 设为 `demo` 可激活演示环境配置（`application-demo.yml`），正式生产勿开启 |

---

## 相关项目

| 仓库 | 说明 | 线上地址 |
| --- | --- | --- |
| [kmp-admin-vue](https://github.com/penweizgx/kmp-admin-vue) | 演示环境前端项目（管理后台） | [https://demo.doixiao.com/](https://demo.doixiao.com/) |
| [kmp-mobile](https://github.com/penweizgx/kmp-mobile) | 移动端 H5 / 小程序（家校端与移动教务考勤） | [https://h5-demo.doixiao.com/](https://h5-demo.doixiao.com/) |
| [kmp-help](https://github.com/penweizgx/kmp-help) | 帮助文档 | [https://demo.doixiao.com/help/](https://demo.doixiao.com/help/) |
| [kmp-website](https://github.com/penweizgx/kmp-website) | 产品网站 | [https://www.doixiao.com/](https://www.doixiao.com/) |
