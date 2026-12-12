package com.soothingtech.glean.ingest.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.account.facade.UserFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.ingest.api.dto.QqOfficialLoginRequest;
import com.soothingtech.glean.ingest.api.dto.QqOfficialLoginView;
import com.soothingtech.glean.ingest.domain.QqOfficialBindingEntity;
import com.soothingtech.glean.ingest.domain.QqOfficialBindingRepository;
import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.gateway.QqOfficialApiClient;
import com.soothingtech.glean.ingest.gateway.QqOfficialCredentials;
import com.soothingtech.glean.ingest.gateway.QqOfficialGatewayClient;
import com.soothingtech.glean.ingest.gateway.QqOfficialSecretCipher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * QQ 官方机器人登录入口（采集页 QQBot）。
 *
 * <p>与 {@code /bot/qq-official} 转发入口的关系：
 * <ul>
 *   <li>页面登录：保存 AppID/AppSecret（AppSecret 加密落库），由本服务直连平台 Gateway</li>
 *   <li>转发入口：桥接进程（DSH 等）推送事件，归属用户来自 YML 的 bind-phone / bind-user-id</li>
 * </ul>
 * 两条路径共用 {@link QqOfficialGatewayClient} 的连接状态；页面登录者优先成为事件归属用户。
 */
@Service
public class QqOfficialLoginService {

    private static final Logger log = LoggerFactory.getLogger(QqOfficialLoginService.class);

    /** 开放平台 AppID 为纯数字，长度留出沙箱/私有部署余量 */
    private static final Pattern APP_ID_PATTERN = Pattern.compile("\\d{5,32}");
    private static final int SECRET_MIN_LENGTH = 8;
    private static final int SECRET_MAX_LENGTH = 128;

    private final QqOfficialBindingRepository bindingRepository;
    private final QqOfficialSecretCipher cipher;
    private final QqOfficialApiClient apiClient;
    private final QqOfficialGatewayClient gatewayClient;
    private final QqOfficialCredentials credentials;
    private final ConsentFacade consentFacade;
    private final UserFacade userFacade;
    private final IngestApplicationService ingestService;

    public QqOfficialLoginService(QqOfficialBindingRepository bindingRepository,
                                  QqOfficialSecretCipher cipher,
                                  QqOfficialApiClient apiClient,
                                  QqOfficialGatewayClient gatewayClient,
                                  QqOfficialCredentials credentials,
                                  ConsentFacade consentFacade,
                                  UserFacade userFacade,
                                  IngestApplicationService ingestService) {
        this.bindingRepository = bindingRepository;
        this.cipher = cipher;
        this.apiClient = apiClient;
        this.gatewayClient = gatewayClient;
        this.credentials = credentials;
        this.consentFacade = consentFacade;
        this.userFacade = userFacade;
        this.ingestService = ingestService;
    }

    /**
     * 进程重启后恢复页面登录：先于 {@code QqOfficialGatewayClient#start()} 执行（@Order(0)），
     * 这样 {@code gateway-enabled=true} 的 YML 自动连接不会覆盖页面凭据。
     */
    @EventListener(ApplicationReadyEvent.class)
    @Order(0)
    public void restoreOnStartup() {
        try {
            bindingRepository.findFirstByOrderByUpdatedAtDesc().ifPresent(binding -> {
                try {
                    String secret = cipher.decrypt(binding.getAppSecretCipher());
                    log.info("恢复 QQ 官方机器人登录 appId={}（用户 {}）",
                            binding.getAppId(), binding.getUserId());
                    gatewayClient.connectFor(binding.getUserId(), binding.getAppId(), secret);
                } catch (RuntimeException e) {
                    log.warn("QQ 官方登录凭据恢复失败 appId={}：{}", binding.getAppId(), e.getMessage());
                }
            });
        } catch (DataAccessException e) {
            log.warn("读取 QQ 官方登录凭据失败：{}", e.getMessage());
        }
    }

    public QqOfficialLoginView status(UUID userId) {
        QqOfficialBindingEntity binding = bindingRepository.findById(userId).orElse(null);
        String state = gatewayClient.state();
        String mode;
        if (binding != null) {
            mode = QqOfficialLoginView.MODE_PAGE;
        } else if (!QqOfficialGatewayClient.STATE_DISCONNECTED.equals(state)) {
            mode = QqOfficialLoginView.MODE_ENV;
        } else {
            mode = QqOfficialLoginView.MODE_NONE;
        }
        // 没填绑定手机号时，事件归属就是当前登录账号，展示上回落到账号手机号
        String bindPhone = binding == null ? null : binding.getBindPhone();
        if (bindPhone == null && (binding != null || QqOfficialLoginView.MODE_ENV.equals(mode))) {
            bindPhone = userFacade.findPhoneByUserId(userId).orElse(null);
        }
        // 环境变量模式没有页面凭据，但仍在运行时把生效的 AppID 回显出来
        String appId = binding != null
                ? binding.getAppId()
                : (QqOfficialLoginView.MODE_ENV.equals(mode) ? credentials.appId() : null);
        return new QqOfficialLoginView(
                binding != null,
                mode,
                appId,
                binding == null ? null : binding.getAppSecretHint(),
                maskPhone(bindPhone),
                state,
                gatewayClient.botName(),
                gatewayClient.lastError(),
                binding == null ? null : Times.of(binding.getUpdatedAt()));
    }

    /**
     * 登录并连接：先用传入凭据换一次 token 做快速失败，成功后加密落库并重连 Gateway。
     *
     * <p>网络不可达时不阻断保存（换 token 的启动错误会由连接状态与 {@code lastError} 暴露），
     * 但平台明确返回的凭据错误直接拒绝。
     */
    public QqOfficialLoginView login(UUID userId, QqOfficialLoginRequest request) {
        consentFacade.atLeast(userId, ConsentLevel.L2);
        if (request == null) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "请求体不能为空");
        }
        String appId = trim(request.appId());
        String appSecret = trim(request.appSecret());
        String bindPhone = trim(request.bindPhone());
        if (appId == null || !APP_ID_PATTERN.matcher(appId).matches()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "AppID 应为 5–32 位数字（QQ 开放平台机器人 AppID）");
        }
        if (appSecret == null || appSecret.length() < SECRET_MIN_LENGTH || appSecret.length() > SECRET_MAX_LENGTH) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400,
                    "AppSecret 长度应在 " + SECRET_MIN_LENGTH + "–" + SECRET_MAX_LENGTH + " 个字符之间");
        }
        if (bindPhone != null && userFacade.findUserIdByPhone(bindPhone).isEmpty()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "绑定手机号不存在：" + maskPhone(bindPhone));
        }

        try {
            apiClient.verifyCredentials(appId, appSecret);
            log.info("QQ 官方凭据校验通过 appId={}", appId);
        } catch (IllegalStateException e) {
            // 平台明确拒绝了 AppID/AppSecret：不落库，避免反复无效重连
            throw new BizException(ErrorCodes.QQ_OFFICIAL_LOGIN_FAILED, 400,
                    "AppID 或 AppSecret 校验未通过：" + e.getMessage());
        } catch (Exception e) {
            // 网络不可达等：仍然保存并尝试连接，失败原因会体现在 lastError
            log.warn("QQ 官方凭据校验时无法连通开放平台，先保存凭据再尝试连接：{}", rootMessage(e));
        }

        QqOfficialBindingEntity binding = bindingRepository.findById(userId)
                .map(existing -> {
                    existing.update(appId, cipher.encrypt(appSecret),
                            QqOfficialSecretCipher.hint(appSecret), bindPhone);
                    return existing;
                })
                .orElseGet(() -> new QqOfficialBindingEntity(userId, appId,
                        cipher.encrypt(appSecret), QqOfficialSecretCipher.hint(appSecret), bindPhone));
        bindingRepository.save(binding);

        gatewayClient.connectFor(userId, appId, appSecret);
        ingestService.updateSourceStatus(userId, SourceType.QQ_OFFICIAL, true, "已登录 QQBot，正在连接平台 Gateway");
        return status(userId);
    }

    /** 手动重连：有页面凭据就按凭据重连，否则沿用环境变量连接 */
    public QqOfficialLoginView reconnect(UUID userId) {
        consentFacade.atLeast(userId, ConsentLevel.L2);
        QqOfficialBindingEntity binding = bindingRepository.findById(userId).orElse(null);
        if (binding != null) {
            String secret = cipher.decrypt(binding.getAppSecretCipher());
            gatewayClient.connectFor(userId, binding.getAppId(), secret);
            ingestService.updateSourceStatus(userId, SourceType.QQ_OFFICIAL, true, "手动重连中");
            log.info("手动重连 QQ 官方机器人（用户 {}，appId={}）", userId, binding.getAppId());
            return status(userId);
        }
        if (!gatewayClient.reconnect()) {
            throw new BizException(ErrorCodes.BOT_ADAPTER_UNAVAILABLE, 200,
                    "QQBot 尚未登录，请先填写 AppID / AppSecret 登录");
        }
        ingestService.updateSourceStatus(userId, SourceType.QQ_OFFICIAL, true, "手动重连中");
        log.info("手动重连 QQ 官方机器人（用户 {}，环境变量凭据）", userId);
        return status(userId);
    }

    /** 退出登录：删除页面凭据并断开 Gateway（环境变量凭据也一并断开，直到进程重启） */
    public QqOfficialLoginView logout(UUID userId) {
        QqOfficialBindingEntity binding = bindingRepository.findById(userId).orElse(null);
        if (binding != null) {
            bindingRepository.delete(binding);
        }
        gatewayClient.disconnect();
        ingestService.markSourceDisconnected(userId, SourceType.QQ_OFFICIAL, "已退出登录");
        log.info("QQ 官方机器人已退出登录（用户 {}，页面凭据={}）", userId, binding != null);
        return status(userId);
    }

    private static String trim(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    /** 138****0000 */
    static String maskPhone(String phone) {
        String trimmed = trim(phone);
        if (trimmed == null) {
            return null;
        }
        if (trimmed.length() < 7) {
            return "****";
        }
        return trimmed.substring(0, 3) + "****" + trimmed.substring(trimmed.length() - 4);
    }

    private static String rootMessage(Throwable e) {
        Throwable current = e;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getClass().getSimpleName() + ": " + current.getMessage();
    }
}
