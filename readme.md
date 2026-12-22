# arthas 插件

一个基于 Arthas 4.1.7 的扩展包，提供两个实用命令：

- `mock`：动态修改方法行为
- `springboot`：给 Spring Boot / Spring MVC 应用注入 HTTP 代理路由

同时还增强了 `ObjectView`，可忽略 Jacoco 注入字段。

## 你会得到什么

构建或发布后，通常只需要关注这个文件：

- `arthas-plugin-0.0.1.jar`

它的作用是：**增强你手头官方 Arthas 解压目录中的 `arthas-core.jar`**。

## 如何使用

先准备一份官方 `arthas-bin.zip`，解压后进入目录，执行：

```zsh
java -jar arthas-plugin-0.0.1.jar
```

执行完成后：

- 当前目录下的 `arthas-core.jar` 会被替换为增强版本
- 原始文件会备份为 `arthas-core.jar.bak`

之后像平常一样启动 Arthas 即可。

## mock 命令

查看帮助：

```text
help mock
```

常见示例：

```text
# 方法执行前直接改返回值（方法体不执行）
mock demo.MathGame primeFactors -b '#this.returnObj=@java.util.Arrays@asList(99991,99989)'

# 方法执行后改返回值（方法体正常执行，再把结果替换成 null）
mock demo.MathGame primeFactors -a '#this.returnObj=null'

# 方法执行前抛出指定异常（方法体不执行）
mock demo.PayService pay -e 'new java.lang.IllegalStateException("支付失败")'

# 方法执行后抛出异常
mock demo.PayService pay -a '#this.throwExp=new java.lang.IllegalStateException("支付失败")'

# 清除单个 mock
mock demo.MathGame primeFactors --clear

# 查看当前生效的 mock
mock --list

# 清除全部 mock
mock --clear-all
```

### 选项一览

| 选项 | 说明 |
| --- | --- |
| `-b/--beforeOgnl` | 方法执行前执行 OGNL，可改入参或直接返回 |
| `-a/--afterOgnl` | 方法执行后执行 OGNL，可替换返回值或抛异常 |
| `-e/--exception` | 抛异常：表达式结果必须是 `Throwable`，方法体不执行 |
| `-j/--json` | 预载 JSON 到 `#this.json`（别名 `#json`），支持 `@type` 多态 |
| `--clear` | 清除指定类+方法的 mock |
| `--clear-all` | 清除全部 mock |
| `--list` | 列出当前生效的 mock（含 `before/after/json/exception/strict`） |
| `--regex` | 类名、方法名按正则匹配（默认通配符匹配） |
| `-v/--verbose` | 输出增强后的字节码反编译结果 |

> 注意：`--clear` 依赖“类名+方法名”，`--clear-all` 会遍历本进程安装过的全部 mock；
> `-e` 的表达式在安装后运行时求值，写错（结果不是 `Throwable`）会在调用该方法时报
> `IllegalArgumentException: mock --exception expression must evaluate to java.lang.Throwable`。

### strict 提示

`mock` 里的 OGNL 表达式遵循 Arthas 默认 strict 语义。

如果表达式包含赋值，例如：

```text
#this.returnObj=...
```

通常需要先执行：

```text
options strict false
```

否则会看到 Arthas 默认提示：

```text
By default, strict mode is true, not allowed to set object properties.
Want to set object properties, execute `options strict false`
```

## springboot 命令

查看帮助：

```text
help springboot
```

当前提供 `--proxy-http`：

- 检查当前 JVM 是否存在 Spring MVC Controller
- 若存在，则动态注入一条 Spring MVC 路由
- 将该路由下的请求转发到 Arthas HTTP 端口

常见示例：

```text
# 默认路由 /arthas/** -> 127.0.0.1:8563
springboot --proxy-http

# 自定义路由和目标端口
springboot --proxy-http --route /arthas/** --target-port 8563

# 自定义目标地址
springboot --proxy-http --route /arthas/** --target-host 127.0.0.1 --target-port 8563

# 开启 AES 加密转发
springboot --proxy-http --encrypt --encrypt-key arthas --encrypt-iv 0123456789abcdef
```

成功时输出类似：

```text
Route injected successfully: /arthas/** -> 127.0.0.1:8563
```

如果未找到可用 Controller，则会提示：

```text
No Spring Boot controllers found in current JVM.
```

### 已知边界

- 只支持 Spring MVC（`RequestMappingHandlerMapping`），不支持 WebFlux。
- 同一路由重复注入会先反注册旧路由再注入，不会残留 `Ambiguous mapping`；但当前**没有**
  `--remove`/`--list` 入口，撤销注入只能重启 JVM。
- `--encrypt` 是对称 AES（`AES/CBC/PKCS5Padding`）：请求体必须是密文，响应体会被加密且
  `Content-Type` 改写为 `text/plain;charset=UTF-8`，因此浏览器直接打开页面不可用，需要自己的
  客户端加解密。
- 转发是整包缓冲（非流式），超大上传/下载注意内存占用。

## 常见问题

### `mock` 没生效？

优先检查：

1. 类名、方法名是否匹配
2. 是否需要先执行 `options strict false`
3. 是否已用 `--clear` / `--clear-all` 清掉旧规则
4. 当前是否确实在使用增强后的 Arthas

### `springboot --proxy-http` 没注入成功？

优先检查：

1. 当前 JVM 是否为 Spring Boot / Spring MVC Web 应用
2. 是否存在可被发现的 Controller
3. 目标 Arthas HTTP 端口是否已启动并可访问

## 构建

如果你需要自己构建：

```zsh
cd "/Users/aiden/IdeaProjects/github/arthas-plugin"
mvn -pl arthas-plugin verify
```

常用验证命令：

```zsh
# mock 单测
mvn -pl arthas-plugin -Dtest=MockCommandTest test

# springboot 单测
mvn -pl arthas-plugin -Dtest=SpringBootCommandTest test

# 制品级集成测试（会用官方 arthas-bin 真实增强并 attach，需要能访问 Maven 中央仓库/本地仓库已有 arthas-bin）
mvn -pl arthas-plugin -Dit.test=ArthasBootIntegrationIT verify

# 全量回归（单测 + 制品级集成测试）
mvn -pl arthas-plugin verify
```

集成测试覆盖：strict 拦截、`mock --list`、`mock -e` 抛异常、Spring CGLIB mock、
Controller 泛型返回 mock、`springboot --proxy-http` 注入与重复注入替换。


