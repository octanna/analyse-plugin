package net.analyse.core.model;

public class AnalyseConfig {
    private String apiKey = "";
    private String endpoint = "https://analyse.mechobliterate.com/api/v1/ingest";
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
    public int getBatchIntervalSeconds() { return batchIntervalSeconds; }
    public void setBatchIntervalSeconds(int v) { this.batchIntervalSeconds = v; }
    public int getMaxBatchSize() { return maxBatchSize; }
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
    public int getUpdateCheckPeriodHours() { return updateCheckPeriodHours; }
    public void setUpdateCheckPeriodHours(int v) { this.updateCheckPeriodHours = v; }
    public boolean isNotifyOnJoin() { return notifyOnJoin; }
    public void setNotifyOnJoin(boolean v) { this.notifyOnJoin = v; }

    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank() && endpoint != null && endpoint.startsWith("https://");
    }
}
