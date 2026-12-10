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
 * </ul>
 */
public interface ExtractionGateway {

    /** 抽取；不可用或失败返回 empty */
    Optional<Draft> extract(String text);

    /** 提示词/实现版本，写进任务证据便于回归对比 */
    String promptVersion();
}
