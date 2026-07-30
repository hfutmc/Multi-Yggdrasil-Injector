package dev.whisperlyric.multiyggdrasil.injector.config;

import java.util.ArrayList;
import java.util.List;

/**
 * 官方 Yggdrasil 源
 */
public class OfficialYggdrasilSource extends BaseYggdrasilSource {
    private final String sessionHost;
    private final String servicesHost;
    private final String profilesHost;

    public OfficialYggdrasilSource(String name, String sessionHost, String servicesHost, String profilesHost, int ordinal) {
        super(name, ordinal);
        this.sessionHost = sessionHost;
        this.servicesHost = servicesHost;
        this.profilesHost = profilesHost;
    }

    @Override
    public YggdrasilSourceType getType() {
        return YggdrasilSourceType.OFFICIAL;
    }

    @Override
    public String getSessionRoot() {
        return sessionHost;
    }

    @Override
    public String getServicesRoot() {
        return servicesHost;
    }

    @Override
    public String getProfilesRoot() {
        return profilesHost;
    }

    @Override
    public List<String> serialize() {
        List<String> lines = new ArrayList<>();
        lines.add("type = " + YggdrasilSourceType.OFFICIAL.name());
        lines.add("sessionHost = " + sessionHost);
        lines.add("servicesHost = " + servicesHost);
        lines.add("profilesHost = " + profilesHost);
        lines.add("ordinal = " + ordinal);
        return lines;
    }
}