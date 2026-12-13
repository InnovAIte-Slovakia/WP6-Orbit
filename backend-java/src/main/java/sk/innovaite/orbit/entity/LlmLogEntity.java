package sk.innovaite.orbit.entity;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public class LlmLogEntity {

    private UUID id;
    private Instant startTime;
    private Instant endTime;
    private String model;
    private String keyAlias;
    private String teamAlias;
    private String userAgent;
    private Integer promptTokens;
    private Integer completionTokens;
    private Integer reasoningTokens;
    private Double spend;
    private String status;
    private String cacheHit;
    private Boolean hasToolCalls;
    private Boolean hasContent;
    private Boolean hasReasoning;
    private String finishReason;
    private Integer messagesCount;
    private String callType;
    private String requestId;
    private String modelId;
    private String modelGroup;
    private String customLlmProvider;
    private String apiBase;
    private String user;
    private String requesterIp;
    private String sessionId;
    private Integer totalTokens;
    private String contentText;
    private Map<String, Object> requestPayload;
    private Map<String, Object> responsePayload;
    private Instant etlAt;
    private String etlSource;
    private String agentId;
    private String mcpNamespacedToolName;
    private String organizationId;
    private Integer requestDurationMs;

    public LlmLogEntity() {
        // No-arg constructor required for Jackson deserialization and ORM/reflection-based instantiation
    }

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public Instant getStartTime() {
        return startTime;
    }

    public void setStartTime(Instant startTime) {
        this.startTime = startTime;
    }

    public Instant getEndTime() {
        return endTime;
    }

    public void setEndTime(Instant endTime) {
        this.endTime = endTime;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getKeyAlias() {
        return keyAlias;
    }

    public void setKeyAlias(String keyAlias) {
        this.keyAlias = keyAlias;
    }

    public String getTeamAlias() {
        return teamAlias;
    }

    public void setTeamAlias(String teamAlias) {
        this.teamAlias = teamAlias;
    }

    public String getUserAgent() {
        return userAgent;
    }

    public void setUserAgent(String userAgent) {
        this.userAgent = userAgent;
    }

    public Integer getPromptTokens() {
        return promptTokens;
    }

    public void setPromptTokens(Integer promptTokens) {
        this.promptTokens = promptTokens;
    }

    public Integer getCompletionTokens() {
        return completionTokens;
    }

    public void setCompletionTokens(Integer completionTokens) {
        this.completionTokens = completionTokens;
    }

    public Integer getReasoningTokens() {
        return reasoningTokens;
    }

    public void setReasoningTokens(Integer reasoningTokens) {
        this.reasoningTokens = reasoningTokens;
    }

    public Double getSpend() {
        return spend;
    }

    public void setSpend(Double spend) {
        this.spend = spend;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getCacheHit() {
        return cacheHit;
    }

    public void setCacheHit(String cacheHit) {
        this.cacheHit = cacheHit;
    }

    public Boolean getHasToolCalls() {
        return hasToolCalls;
    }

    public void setHasToolCalls(Boolean hasToolCalls) {
        this.hasToolCalls = hasToolCalls;
    }

    public Boolean getHasContent() {
        return hasContent;
    }

    public void setHasContent(Boolean hasContent) {
        this.hasContent = hasContent;
    }

    public Boolean getHasReasoning() {
        return hasReasoning;
    }

    public void setHasReasoning(Boolean hasReasoning) {
        this.hasReasoning = hasReasoning;
    }

    public String getFinishReason() {
        return finishReason;
    }

    public void setFinishReason(String finishReason) {
        this.finishReason = finishReason;
    }

    public Integer getMessagesCount() {
        return messagesCount;
    }

    public void setMessagesCount(Integer messagesCount) {
        this.messagesCount = messagesCount;
    }

    public String getCallType() {
        return callType;
    }

    public void setCallType(String callType) {
        this.callType = callType;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public String getModelId() {
        return modelId;
    }

    public void setModelId(String modelId) {
        this.modelId = modelId;
    }

    public String getModelGroup() {
        return modelGroup;
    }

    public void setModelGroup(String modelGroup) {
        this.modelGroup = modelGroup;
    }

    public String getCustomLlmProvider() {
        return customLlmProvider;
    }

    public void setCustomLlmProvider(String customLlmProvider) {
        this.customLlmProvider = customLlmProvider;
    }

    public String getApiBase() {
        return apiBase;
    }

    public void setApiBase(String apiBase) {
        this.apiBase = apiBase;
    }

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public String getRequesterIp() {
        return requesterIp;
    }

    public void setRequesterIp(String requesterIp) {
        this.requesterIp = requesterIp;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public Integer getTotalTokens() {
        return totalTokens;
    }

    public void setTotalTokens(Integer totalTokens) {
        this.totalTokens = totalTokens;
    }

    public String getContentText() {
        return contentText;
    }

    public void setContentText(String contentText) {
        this.contentText = contentText;
    }

    public Map<String, Object> getRequestPayload() {
        return requestPayload;
    }

    public void setRequestPayload(Map<String, Object> requestPayload) {
        this.requestPayload = requestPayload;
    }

    public Map<String, Object> getResponsePayload() {
        return responsePayload;
    }

    public void setResponsePayload(Map<String, Object> responsePayload) {
        this.responsePayload = responsePayload;
    }

    public Instant getEtlAt() {
        return etlAt;
    }

    public void setEtlAt(Instant etlAt) {
        this.etlAt = etlAt;
    }

    public String getEtlSource() {
        return etlSource;
    }

    public void setEtlSource(String etlSource) {
        this.etlSource = etlSource;
    }

    public String getAgentId() {
        return agentId;
    }

    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    public String getMcpNamespacedToolName() {
        return mcpNamespacedToolName;
    }

    public void setMcpNamespacedToolName(String mcpNamespacedToolName) {
        this.mcpNamespacedToolName = mcpNamespacedToolName;
    }

    public String getOrganizationId() {
        return organizationId;
    }

    public void setOrganizationId(String organizationId) {
        this.organizationId = organizationId;
    }

    public Integer getRequestDurationMs() {
        return requestDurationMs;
    }

    public void setRequestDurationMs(Integer requestDurationMs) {
        this.requestDurationMs = requestDurationMs;
    }

    public String getRequestContent() {
        if (requestPayload == null) {
            return null;
        }
        ObjectMapper mapper = new ObjectMapper();
        try {
            return mapper.writeValueAsString(requestPayload);
        } catch (Exception e) {
            return null;
        }
    }

    public String getResponseContent() {
        if (responsePayload == null) {
            return null;
        }
        ObjectMapper mapper = new ObjectMapper();
        try {
            return mapper.writeValueAsString(responsePayload);
        } catch (Exception e) {
            return null;
        }
    }

    public String getRequest() {
        return getRequestContent();
    }

    public String getResponse() {
        return getResponseContent();
    }

    @Override
    public String toString() {
        return "LlmLogEntity{" +
                "id=" + id +
                ", requestId='" + requestId + '\'' +
                ", startTime=" + startTime +
                ", endTime=" + endTime +
                ", model='" + model + '\'' +
                ", keyAlias='" + keyAlias + '\'' +
                ", teamAlias='" + teamAlias + '\'' +
                ", userAgent='" + userAgent + '\'' +
                ", promptTokens=" + promptTokens +
                ", completionTokens=" + completionTokens +
                ", reasoningTokens=" + reasoningTokens +
                ", spend=" + spend +
                ", status='" + status + '\'' +
                ", cacheHit='" + cacheHit + '\'' +
                ", hasToolCalls=" + hasToolCalls +
                ", hasContent=" + hasContent +
                ", hasReasoning=" + hasReasoning +
                ", finishReason='" + finishReason + '\'' +
                ", messagesCount=" + messagesCount +
                ", callType='" + callType + '\'' +
                '}';
    }
}
