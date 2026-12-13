package com.soothingtech.glean.task.extract;

import java.util.Optional;

/**
 * 大模型抽取网关（#35）。实现方负责供应商差异（鉴权、超时、重试、熔断）。
 *
 * <p>契约：
 * <ul>
 *   <li>不可用、超时、返回不合法 → 返回 {@link Optional#empty()}，**不抛异常**，
 *       由调用方退回规则结果（抽取失败不能让任务丢失）</li>
 *   <li>返回的 {@link Draft} 只应包含模型有把握的字段；缺字段留 null</li>
 *   <li>相对时间必须以 {@link ExtractionRequest#capturedAt()} 为基准解析</li>
 * </ul>
 */
public interface ExtractionGateway {

    /** 兼容旧调用：没有捕获时间时只做不含相对时间的抽取 */
    default Optional<Draft> extract(String text) {
        return extract(new ExtractionRequest(text, null, null));
    }

    /** 抽取；不可用或失败返回 empty */
    Optional<Draft> extract(ExtractionRequest request);

    /** 当前请求是否会真正调用模型；默认视为可用，桩实现返回 false */
    default boolean isEnabled(ExtractionRequest request) {
        return true;
    }

    /** 提示词/实现版本，写进任务证据便于回归对比 */
    String promptVersion();

    /** 带用户上下文的版本：本机配置按用户隔离时应覆写此方法 */
    default String promptVersion(ExtractionRequest request) {
        return promptVersion();
    }

    /** 最近一次抽取失败原因（同步调用后读取；成功或未调用返回 null） */
    default String lastFailure() {
        return null;
    }
}
