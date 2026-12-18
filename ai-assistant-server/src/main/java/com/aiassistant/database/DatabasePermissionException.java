package com.aiassistant.database;

/** Safe to expose to both chat transports. Never include host policy details. */
public final class DatabasePermissionException extends SecurityException {
    public static final String CODE = "DATABASE_PERMISSION_ERROR";

    DatabasePermissionException() {
        super("未获得当前数据范围的查询权限，请确认登录身份和查库授权。");
    }

    public String frame() {
        return "[" + CODE + "] " + getMessage();
    }
}
