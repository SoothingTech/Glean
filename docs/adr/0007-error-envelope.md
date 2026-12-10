# 0007 错误信封与错误重派

- 状态：已采纳（PR #83）
- 日期：2026-12

## 背景

烟测时发现：**任何不存在的路径都返回 401「未认证」**。

```
GET /api/v1/definitely-not-a-route -> 401 {"code":"E5001","message":"未认证或令牌已失效"}
GET /api/v1/auth/sms-code (GET)   -> 401        # 应为 405
```

根因：请求没有 handler 时，Servlet 容器会做 **ERROR dispatch** 到 `/error`；
而安全链是 `anyRequest().authenticated()`，这次重派也被拦下，
于是 401 覆盖了真实的 404/405。

同一个机制还制造过一次假象：写接口违反唯一键抛 `DataIntegrityViolation`，
`/error` 重派把它变成 401，排查时一直以为是鉴权问题（#67 里踩过）。

## 决定

1. 安全链放行 `DispatcherType.ERROR`，并放行 `/error` 本身
   （`/error` 只吐错误信息，不含任何业务数据）。
2. 新增 `ApiErrorController` 接管 `/error`，返回全站统一的
   `{code, message}` 信封，不再吐 Spring 默认的白板 JSON。
3. 业务异常仍由 `GlobalExceptionHandler` 负责；`/error` 只兜「没有 handler / 方法不支持」这类。
4. 404/405 统一用公共段 `E9001`（公共段没有更细的码；**状态码本身**才是客户端该看的）。

## 影响

- 客户端能区分「路径写错(404)」「方法写错(405)」「令牌过期(401)」。
- 排查 500 时不会再被伪装成鉴权问题。
- 未认证访问受保护路径仍是 401（`E5001`），健康检查仍公开。

## 验证

- 真实服务 curl：404 → `{"code":"E9001","message":"接口不存在：/api/v1/nope"}`；405 → E9001；无 token → 401 E5001。
- 单测 4 条；**MockMvc 不做容器级 ERROR dispatch**，所以用例是直接把错误属性喂给 `/error`，
  真实状态码以 curl 证据为准（这条限制写进了测试注释）。

## 备选方案

- 只在安全链放行 ERROR dispatch、不接管 `/error`：能修好状态码，但响应体是 Spring 默认
  `{timestamp,status,error,path}`，与全站契约不一致。
- 给 404 单独定义 `E9004`：能更精确，但会让「参数不合法(400/404/405)」分散到多个码，
  客户端处理反而更复杂；公共段继续保持一个 `E9001`。
