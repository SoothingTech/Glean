package com.soothingtech.glean.ingest.api.dto;

/**
 * QQ 官方机器人登录请求。
 *
 * @param appId     开放平台 AppID（纯数字）
 * @param appSecret 开放平台 AppSecret；只用于换 token 与连接，不接受回显
 * @param bindPhone 可选：事件归属手机号，须为已注册用户
 */
public record QqOfficialLoginRequest(String appId, String appSecret, String bindPhone) {
}
