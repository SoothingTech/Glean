package com.soothingtech.glean.task.profile;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 用户信息库的本机存储配置。
 */
@ConfigurationProperties(prefix = "glean.task.profile")
public class UserProfileProperties {

    /** 本机目录：每个用户一个 JSON，默认 server/data/profile */
    private String dir = "data/profile";

    /** 是否允许读写本机信息库；测试环境关闭，避免读取开发机数据 */
    private boolean localEnabled = true;

    public String getDir() {
        return dir;
    }

    public void setDir(String dir) {
        this.dir = dir;
    }

    public boolean isLocalEnabled() {
        return localEnabled;
    }

    public void setLocalEnabled(boolean localEnabled) {
        this.localEnabled = localEnabled;
    }
}
