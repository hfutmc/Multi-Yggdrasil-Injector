# MultiYggdrasil Injector

基于 Java Agent 的多 Yggdrasil 认证源注入器，支持 Minecraft 服务端和 Velocity 代理。

## 功能特性

- ✅ 支持多个 Yggdrasil 认证源（官方、LittleSkin、ElyBy 等）
- ✅ 基于 Java Agent，无需模组加载器
- ✅ 支持 Minecraft 服务端
- ✅ 支持 Velocity 代理服务器
- ✅ 配置文件自动生成和管理
- ✅ 优先级排序机制
- ✅ 响应验证逻辑，避免空响应问题
- ✅ 完善的错误处理和日志记录

## 架构设计

参考 [authlib-injector](https://github.com/yushijinhun/authlib-injector/) 的成熟架构：

```
字节码注入 (ASM)
    ↓
Hook 方法调用
    ↓
业务逻辑实现
```

### 核心组件

| 组件 | 说明 |
|------|------|
| `Premain` | Java Agent 入口点 |
| `InjectorClassTransformer` | 类转换器管理器 |
| `YggdrasilAuthServiceTransformer` | 认证服务转换器 |
| `YggdrasilSessionServiceTransformer` | Session 服务转换器 |
| `YggdrasilAuthServiceHook` | 认证服务 Hook（反射注入 Environment） |
| `YggdrasilSessionServiceHook` | Session 服务 Hook（响应验证） |
| `ConfigAgent` | 配置文件解析和管理 |

## 使用方法

### 1. 构建

```bash
./gradlew build
```

构建产物位于 `build/libs/MultiYggdrasilInjector-1.0.0.jar`

### 2. 配置

创建配置文件 `config/multi-yggdrasil.ini`：

```ini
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

### 3. 启动

**Minecraft 服务端：**
```bash
java -javaagent:MultiYggdrasilInjector-1.0.0.jar -jar server.jar
```

**Velocity 代理：**
```bash
java -javaagent:MultiYggdrasilInjector-1.0.0.jar -jar velocity.jar
```

## 配置说明

### 源类型

| 类型 | 说明 | 必需字段 |
|------|------|---------|
| `OFFICIAL` | 官方或镜像源 | sessionHost, servicesHost, profilesHost |
| `BLESSING_SKIN` | BlessingSkin 皮肤站 | apiRoot |

### 优先级

`ordinal` 值越小优先级越高，优先级高的源会被优先使用。

## 开发状态

✅ **功能完整，可进行测试**

- [x] Java Agent 框架
- [x] 配置文件解析
- [x] 多源配置支持
- [x] YggdrasilAuthenticationService 字节码转换
- [x] YggdrasilMinecraftSessionService 字节码转换
- [x] Environment 多源注入
- [x] 响应验证逻辑
- [x] 完善的错误处理
- [ ] 实际环境测试
- [ ] 性能优化

## 技术亮点

1. **成熟的架构**：参考 authlib-injector 的生产级实现
2. **分离关注点**：字节码操作与业务逻辑分离
3. **易于调试**：Hook 方法可用标准 Java 调试器
4. **自动配置**：首次运行自动生成配置文件
5. **完善的日志**：详细的调试信息输出

## 许可证

MIT License

## 作者

Whisperlyric