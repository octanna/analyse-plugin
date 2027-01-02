package com.useanalyse.core.model;

import com.useanalyse.core.http.Endpoints;

public class AnalyseConfig {
    private String apiKey = "";
    private String endpoint = "https://useanalyse.com/api/v1/ingest";
    private int batchIntervalSeconds = 10;
    private int maxBatchSize = 100;
    private String logLevel = "INFO";
    private boolean sendHashedIp = true;
    private boolean sendIpForCountry = true;
    private String defaultReferrer = "";
    private boolean updateCheckEnabled = true;
    private int updateCheckPeriodHours = 24;
    private boolean notifyOnJoin = true;

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getEndpoint() { return endpoint; }
    public void setEndpoint(String endpoint) { this.endpoint = endpoint; }
    /** Seconds between batches, clamped to 5..300 so a typo cannot hammer the API or stall check-ins. */
    public int getBatchIntervalSeconds() { return Math.max(5, Math.min(300, batchIntervalSeconds)); }
    public void setBatchIntervalSeconds(int v) { this.batchIntervalSeconds = v; }
    /** Events per request, clamped to the server's 1..1000 batch limit. */
    public int getMaxBatchSize() { return Math.max(1, Math.min(1000, maxBatchSize)); }
    public void setMaxBatchSize(int v) { this.maxBatchSize = v; }
    public String getLogLevel() { return logLevel; }
    public void setLogLevel(String v) { this.logLevel = v; }
    public boolean isSendHashedIp() { return sendHashedIp; }
    public void setSendHashedIp(boolean v) { this.sendHashedIp = v; }
    public boolean isSendIpForCountry() { return sendIpForCountry; }
    public void setSendIpForCountry(boolean v) { this.sendIpForCountry = v; }
    public String getDefaultReferrer() { return defaultReferrer; }
    public void setDefaultReferrer(String v) { this.defaultReferrer = v; }
    public boolean isUpdateCheckEnabled() { return updateCheckEnabled; }
    public void setUpdateCheckEnabled(boolean v) { this.updateCheckEnabled = v; }
    public int getUpdateCheckPeriodHours() { return Math.max(1, updateCheckPeriodHours); }
    public void setUpdateCheckPeriodHours(int v) { this.updateCheckPeriodHours = v; }
    public boolean isNotifyOnJoin() { return notifyOnJoin; }
    public void setNotifyOnJoin(boolean v) { this.notifyOnJoin = v; }

    /**
     * A key is set and the endpoint is HTTPS (plain HTTP only to this
     * machine, for local testing). The key is a Bearer credential, so it is
     * never sent anywhere else.
     */
    public boolean isConfigured() {
        return hasApiKey() && Endpoints.isSecure(endpoint);
    }

    public boolean hasApiKey() {
        return apiKey != null && !apiKey.isBlank();
    }
}
