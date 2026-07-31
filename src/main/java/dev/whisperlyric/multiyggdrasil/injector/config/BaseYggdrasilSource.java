package dev.whisperlyric.multiyggdrasil.injector.config;

import java.util.List;

/**
 * Yggdrasil 源基类
 */
public abstract class BaseYggdrasilSource implements Comparable<BaseYggdrasilSource> {
    protected final String name;
    protected final int ordinal;

    protected BaseYggdrasilSource(String name, int ordinal) {
        this.name = name;
        this.ordinal = ordinal;
    }

    /**
     * 获取源名称
     * @return 名称
     */
    public String getName() {
        return name;
    }

    /**
     * 获取优先级
     * @return 优先级（越小越优先）
     */
    public int getOrdinal() {
        return ordinal;
    }

    /**
     * 获取源类型
     * @return 类型
     */
    public abstract YggdrasilSourceType getType();

    /**
     * 获取 Session API 根地址
     * @return Session API 根地址
     */
    public abstract String getSessionRoot();

    /**
     * 获取 Services API 根地址
     * @return Services API 根地址
     */
    public abstract String getServicesRoot();

    /**
     * 获取 Profiles API 根地址
     * @return Profiles API 根地址
     */
    public abstract String getProfilesRoot();

    /**
     * 获取 API 根地址（metadata端点）
     * @return API 根地址，不支持返回 null
     */
    public String getApiRoot() {
        return null;
    }

    /**
     * 序列化为配置字符串
     * @return 配置行列表
     */
    public abstract List<String> serialize();

    @Override
    public int compareTo(BaseYggdrasilSource that) {
        return Integer.compare(this.ordinal, that.ordinal);
    }

    @Override
    public String toString() {
        return name + " (ordinal=" + ordinal + ", type=" + getType() + ")";
    }
}