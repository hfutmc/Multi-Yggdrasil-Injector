package dev.whisperlyric.multiyggdrasil.injector.config;

import java.util.ArrayList;
import java.util.List;

/**
 * BlessingSkin Yggdrasil 源
 */
public class BlessingSkinYggdrasilSource extends BaseYggdrasilSource {
    private final String apiRoot;

    public BlessingSkinYggdrasilSource(String name, String apiRoot, int ordinal) {
        super(name, ordinal);
        this.apiRoot = apiRoot;
    }

    @Override
    public YggdrasilSourceType getType() {
        return YggdrasilSourceType.BLESSING_SKIN;
    }

    @Override
    public String getSessionRoot() {
        return apiRoot + "sessionserver";
    }

    @Override
    public String getServicesRoot() {
        return apiRoot + "services";
    }

    @Override
    public String getProfilesRoot() {
        // the Yggdrasil spec puts the name lookup at {apiRoot}/api/profiles/minecraft;
        // {apiRoot}/profiles/profiles/minecraft (what "profiles" here used to give) is a 404
        return apiRoot + "api";
    }

    /**
     * 获取 API 根地址
     * @return API 根地址
     */
    public String getApiRoot() {
        return apiRoot;
    }

    @Override
    public List<String> serialize() {
        List<String> lines = new ArrayList<>();
        lines.add("type = " + YggdrasilSourceType.BLESSING_SKIN.name());
        lines.add("apiRoot = " + apiRoot);
        lines.add("ordinal = " + ordinal);
        return lines;
    }
}