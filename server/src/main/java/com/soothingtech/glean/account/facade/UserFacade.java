package com.soothingtech.glean.account.facade;

import java.util.Optional;
import java.util.UUID;

/**
 * 账号只读查询门面。
 *
 * <p>供其它模块（如落库前的机器人回调绑定）按稳定标识反查用户，
 * 避免直接依赖 {@code account.domain} 的仓储。
 */
public interface UserFacade {

    /** 按手机号查用户 id；不存在时返回空 */
    Optional<UUID> findUserIdByPhone(String phone);

    /** 按用户 id 查手机号；用于展示「默认绑定手机号」等场景 */
    Optional<String> findPhoneByUserId(UUID userId);
}
