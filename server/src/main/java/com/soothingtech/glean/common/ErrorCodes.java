package com.soothingtech.glean.common;

/**
 * 错误码，严格对齐 docs/概要设计-初稿.md 5.8.1 与 5.7.3「错误码归属」。
 *
 * <p>E5xxx 段属账号与授权，已定义 E5001–E5005。新增码必须落在本段空位且永不复用，
 * 因此本次补充 E5006（验证码错误）与公共段 E9001（参数校验）两处，均为文档未覆盖、
 * 但实现必需的场景，需回填到 5.8.1 表格。
 */
public final class ErrorCodes {

    private ErrorCodes() {
    }

    /** 不支持的消息源 */
    public static final String UNSUPPORTED_SOURCE = "E1001";

    /** 附件超限（图片 >10 MB / 语音 >20 MB） */
    public static final String ATTACHMENT_TOO_LARGE = "E1002";

    /** 指纹重复（已去重，静默计数） */
    public static final String DUPLICATE_FINGERPRINT = "E1003";

    /** 机器人适配器不可用 */
    public static final String BOT_ADAPTER_UNAVAILABLE = "E1004";

    /** 外部推理服务不可用或超时 */
    public static final String EXTERNAL_UNAVAILABLE = "E1005";

    /** QQ 官方机器人登录失败（AppID / AppSecret 校验未通过） */
    public static final String QQ_OFFICIAL_LOGIN_FAILED = "E1006";

    /** 未认证 / 令牌过期 */
    public static final String UNAUTHENTICATED = "E5001";

    /** 无权限（已认证但无权访问该资源） */
    public static final String FORBIDDEN = "E5002";

    /** 版本冲突 */
    public static final String VERSION_CONFLICT = "E5003";

    /** 幂等键复用但载荷不同 */
    public static final String IDEMPOTENT_CONFLICT = "E5004";

    /** 授权级别不足 */
    public static final String CONSENT_INSUFFICIENT = "E5005";

    /** 验证码错误或已失效（本模块段空位新增，待回填 5.8.1） */
    public static final String SMS_CODE_INVALID = "E5006";

    /** 未预期的内部错误（公共段新增；5.8.1 与 web CODE_MESSAGES 待回填） */
    public static final String INTERNAL_ERROR = "E9000";

    /** 参数校验失败（公共段补充，文档 5.8.1 未定义 400 类错误码） */
    public static final String BAD_REQUEST = "E9001";

    /** 限流 */
    public static final String RATE_LIMITED = "E9003";

    // ===== 任务中心（glean-task）：E2xxx 段，从 E2001 起，只追加不复用 =====

    /** 任务不存在（同时覆盖"存在但不属于当前用户"，避免越权探测） */
    public static final String TASK_NOT_FOUND = "E2001";

    /** 任务抽取结果不合法（字段越界 / JSON Schema 校验失败），#30 起使用 */
    public static final String TASK_EXTRACTION_INVALID = "E2002";

    /** 任务字段校验失败（用户编辑提交非法值），#34 起使用 */
    public static final String TASK_VALIDATION_FAILED = "E2003";

    /** 任务撤销窗口已过期（默认 5 分钟），#34 起使用 */
    public static final String TASK_UNDO_EXPIRED = "E2004";

    /** 模型不可用或额度耗尽，已降级为规则抽取，#35 起使用 */
    public static final String TASK_MODEL_DEGRADED = "E2005";

    /** 非法状态迁移（5.7.3.4 第 344–353 行），#34 起使用 */
    public static final String TASK_ILLEGAL_TRANSITION = "E2006";

    /** 未启用大模型或未配置 API Key，无法执行 AI 优化 */
    public static final String TASK_LLM_NOT_CONFIGURED = "E2007";

    /** 该待办正在 AI 优化中，请稍候 */
    public static final String TASK_OPTIMIZE_IN_PROGRESS = "E2008";

    /** 该待办没有可还原的原始规则快照 */
    public static final String TASK_NO_RAW_SNAPSHOT = "E2009";

    // ===== 排程引擎（glean-plan）：E3xxx 段，从 E3001 起，只追加不复用 =====

    /** 排程无解：任务在当前视野内排不进任何可用时段 */
    public static final String PLAN_NO_SOLUTION = "E3001";

    /** 方案不存在或已被取代 */
    public static final String PLAN_NOT_FOUND = "E3002";

    /** 方案与新时段冲突：与其它当前方案重叠 */
    public static final String PLAN_CONFLICT = "E3003";

    /** AI 排程预览已过期或不存在 */
    public static final String PLAN_PREVIEW_EXPIRED = "E3004";

    /** 没有可撤回的 AI 排程快照，或已被后续排程覆盖 */
    public static final String PLAN_ROLLBACK_UNAVAILABLE = "E3005";

    /** AI 智能排程生成或校验失败，已保持现有日程不变 */
    public static final String PLAN_AI_FAILED = "E3006";

    // ===== 提醒服务（glean-remind）：E4xxx 段，从 E4001 起，只追加不复用 =====

    /** 提醒不存在或无权访问 */
    public static final String REMINDER_NOT_FOUND = "E4001";

    /** 提醒已取消，不能再确认 */
    public static final String REMINDER_ALREADY_CANCELLED = "E4002";
}