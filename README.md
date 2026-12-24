# MultiYggdrasil Injector

基于 [authlib-injector](https://github.com/yushijinhun/authlib-injector/) 的多 Yggdrasil 认证源注入器，支持 Minecraft 服务端和 Velocity 代理。

## 功能特性

- 支持多个 Yggdrasil 认证源（官方、BlessingSkin 皮肤站等）
- 记住玩家所属的源，并发查询各源：一个源变慢或宕机，不拖累其它源的玩家
- 连续失败的源自动暂停并逐步退避，恢复后自动重新启用
- 所有上游请求都有超时，不会无限挂起
- 跨源皮肤：通过 MineSkin 在后台生成官方 CDN 地址的皮肤副本
- 双模式部署：Java Agent（独立服 / Velocity）或 Velocity 辅助插件
- 同一 jar 既是 agent 也是 plugin
- 自动生成示例配置文件
- 只装服务端即可，客户端不用装

## 版本支持

服务端从 1.7.10 到 26.4 用的是同一个 jar：agent 本身按 Java 8 编译，各版本 authlib 之间的差异由 authlib-injector 和本项目的 TransformUnit 处理。

下面是跑过完整链路的组合：构建出的 jar 作为 `-javaagent`，配上该 Minecraft 版本自带的 authlib 及其依赖，在对应的 Java 上经 authlib 自己的 `hasJoinedServer` 和 `findProfilesByNames` 走本地代理。

| Minecraft | authlib  | Java | 登录验证 | 名字 → UUID |
|-----------|----------|------|-------|------------|
| 1.7.10    | 1.5.21   | 8    | ✓     | ✓          |
| 1.20.1    | 4.0.43   | 17   | ✓     | ✓          |
| 26.3      | 10.0.77  | 21   | ✓     | ✓          |
| 26.4      | 13.0.85  | 25   | ✓     | ✓          |

中间的版本没有逐个这样跑。按 Mojang 版本清单抽查的 47 个 Minecraft 版本共用到 26 个 authlib 版本，这些都对照源码核对了皮肤域名校验、超时常量和响应格式的位置；其中 15 个版本另外用 jar 实测了字节码改写确实生效。

## 架构

```
Java Agent / Velocity Plugin
    ↓
URLFilter 链（HTTP 代理层）                    TransformUnit 链（字节码层）
├─ MultiSourceSessionFilter (hasJoined/join)   ├─ ConstantURLTransformUnit (URL 重写)
├─ MultiSourceQueryProfileFilter               ├─ AuthlibTimeoutTransformUnit (authlib 超时)
├─ MultiSourceQueryUUIDsFilter                 ├─ UnpackTexturesTransformUnit (域名检查绕过)
├─ * (来自 authlib-injector)                   └─ * (来自 authlib-injector)
└─ FallbackProxyFilter (兜底反代，带超时)
    ↓
SourceRouter (粘性路由 / 并发 / 熔断) → 各 Yggdrasil 源
    ↓
MineSkinRestorer (后台生成皮肤副本)
```

### 核心组件

| 组件                                | 说明                                            |
|-----------------------------------|-----------------------------------------------|
| `MultiYggdrasilInjector`          | Agent 入口，初始化 Filter + TransformUnit       |
| `SourceRouter`                    | 路由：记住玩家所属源、并发查询、熔断              |
| `UpstreamClient`                  | 访问认证源的 HTTP 客户端，所有请求都带超时         |
| `MultiSourceSessionFilter`        | hasJoined/join 跨源路由，皮肤副本替换             |
| `MultiSourceQueryProfileFilter`   | Profile 查询                                    |
| `MultiSourceQueryUUIDsFilter`     | 名字 → UUID 查询（新旧两套接口）                  |
| `FallbackProxyFilter`             | 其余请求兜底反代到优先级最高的源                   |
| `AuthlibTimeoutTransformUnit`     | 改写 authlib 等待本地代理的超时                   |
| `UnpackTexturesTransformUnit`     | 字节码绕过皮肤域名检查                            |
| `YggdrasilKeyTransformUnit`       | 注入多源公钥（复用 authlib-injector）             |
| `MineSkinRestorer`                | 后台调用 MineSkin API，缓存结果                   |
| `ConfigAgent` / `YggdrasilConfig` | 配置文件解析                                     |
| `MultiYggdrasilVelocityPlugin`    | Velocity Plugin 入口                            |

## 使用方法

### 构建

```bash
./gradlew test shadowJar
```

需要先把 [authlib-injector](https://github.com/yushijinhun/authlib-injector/releases) 的 jar 放到 `libs/authlib-injector-1.2.8.jar`（`libs/` 不进版本库）。

构建需要 JDK 21。主代码按 Java 8 编译并检查 API 调用，因为 1.7.10～1.16.5 的服务端跑在 Java 8 上。

[CI](.github/workflows/build.yml) 做的是同一件事：从官方地址下载 Gradle 和 authlib-injector（并校验 SHA-256），跑测试，上传 jar。仓库里的 wrapper 指向阿里云镜像，方便国内本地构建；CI 上会临时换成官方源。

产物：`build/libs/MultiYggdrasilInjector-1.0.3.jar`

### 配置

在服务端目录的 `config/multi-yggdrasil.ini`（首次运行自动生成）：

```ini
# 全局选项，可选，省略的键使用默认值
[settings]
gameTimeoutMs = 10000
connectTimeoutMs = 3000
readTimeoutMs = 5000
skinRestore = true
skinWaitMs = 5000

[MojangOfficial]
type = OFFICIAL
sessionHost = https://sessionserver.mojang.com
servicesHost = https://api.minecraftservices.com
profilesHost = https://api.mojang.com
ordinal = 0

[LittleSkin]
type = BLESSING_SKIN
apiRoot = https://littleskin.cn/api/yggdrasil/
ordinal = 1
```

### 部署

**独立服（Forge / Fabric / Spigot / Paper）：**

```bash
java -javaagent:MultiYggdrasilInjector-1.0.3.jar -jar server.jar nogui
```

服务端需保持 `online-mode=true`。

**只需要装在服务端。** 登录验证（hasJoined）由服务端发起，所以只有服务端需要这个 agent。客户端不用装：正版照常登录官方，皮肤站玩家用皮肤站自己的 authlib-injector。

**Velocity 代理：**

**必须同时使用 javaagent 和 plugin**。同一 jar 两种用途：

1. 将 jar 放入 Velocity 的 `plugins/` 目录（配置管理 + 日志集成）
2. 在 Velocity 启动参数中添加 `-javaagent`（字节码转换 + 多源认证）

```bash
java -javaagent:plugins/MultiYggdrasilInjector-1.0.3.jar -jar velocity.jar
```

配置文件放在 Velocity 根目录的 `config/multi-yggdrasil.ini`（首次运行自动生成）。

子服需设为 `online-mode=false`。

## 配置说明

### 源

| 类型              | 说明                                 | 必需字段                                    |
|-----------------|------------------------------------|-----------------------------------------|
| `BLESSING_SKIN` | BlessingSkin 皮肤站（LittleSkin、MUA 等） | apiRoot                                 |
| `OFFICIAL`      | Mojang 官方或镜像                       | sessionHost, servicesHost, profilesHost |

`BLESSING_SKIN` 源的 `apiRoot` 以 `/` 结尾，例如 `https://littleskin.cn/api/yggdrasil/`。登录验证走 `{apiRoot}sessionserver/session/minecraft/hasJoined`，名字查询走 `{apiRoot}api/profiles/minecraft`。

### 全局选项 `[settings]`

| 键                   | 默认     | 说明                                                                                     |
|---------------------|--------|----------------------------------------------------------------------------------------|
| `gameTimeoutMs`     | 10000  | 游戏（authlib）等待本地代理的时间。authlib 自带的值是写死的 5000（MC 1.20.2 起；更早版本的登录验证本来就是 15 秒），本项目用字节码改写它；`0` 表示不改写     |
| `connectTimeoutMs`  | 3000   | 代理连接各认证源的超时                                                                       |
| `readTimeoutMs`     | 5000   | 代理读取各认证源响应的超时                                                                    |
| `skinRestore`       | true   | 用 MineSkin 生成非 Mojang 皮肤的官方副本；`false` 时原样透传 textures                          |
| `skinWaitMs`        | 5000   | 登录时最多等正在生成的皮肤副本多久，不会超过游戏侧超时；`0` 表示不等，先以默认皮肤进服，下次登录换上 |

`connectTimeoutMs + readTimeoutMs` 应小于 `gameTimeoutMs`，否则启动日志会有一条警告。

### 路由与优先级

- **hasJoined**：玩家第一次登录时并发询问所有源，谁答 200 就用谁，并记住「玩家 → 源」；之后的登录只问这个源。
- **join**：按 `ordinal` 顺序逐个尝试，到第一个接受的源为止。join 是客户端发的，只有 agent 也装在客户端时才会经过这里。
- **名字 → UUID**：同一个名字可能在多个源都有，`ordinal` 小的源优先。已登录过的玩家直接问其所属源。
- **熔断**：连续 3 次连不上的源暂停 30 秒，之后每次加倍（最长 5 分钟）。暂停期间不再向它发请求，暂停结束后放行一个探测请求，成功即恢复。
- **结果语义**：有源没答上来时 hasJoined 返回 503（游戏显示 "Authentication servers are down"），只有所有源都明确说「没加入」才返回 204。

## 跨源皮肤

非 Mojang 域名的皮肤（如 `littleskin.cn`）会在后台提交到 MineSkin，生成 `textures.minecraft.net` 上的 Mojang 签名副本。

生成在后台进行。登录时如果副本正在生成，最多等 `skinWaitMs`（默认 5 秒，且不会超过游戏侧超时），所以通常第一次进服就有皮肤；等不到就先以默认皮肤进服，下次登录自动换上。副本没有在生成时（例如被 MineSkin 限流，或这个皮肤上次生成失败）登录不等。某个皮肤生成失败只会让这个皮肤稍后重试，不影响别的玩家。

同一皮肤 URL 的结果只缓存在内存里，服务端重启后要重新生成。

## 许可证

MIT License
