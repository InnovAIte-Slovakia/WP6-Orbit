package sk.innovaite.orbit.controller.dto;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.List;

@JsonPropertyOrder({"enabled", "flowCount", "flows", "totalExecutions", "configFile"})
public class StatusResponse {
    private Boolean enabled;
    private Integer flowCount;
    private List<String> flows;
    private Integer totalExecutions;
    private String configFile;

    public StatusResponse() {}

    public StatusResponse(Boolean enabled, Integer flowCount, List<String> flows, 
                          Integer totalExecutions, String configFile) {
        this.enabled = enabled;
        this.flowCount = flowCount;
        this.flows = flows;
        this.totalExecutions = totalExecutions;
        this.configFile = configFile;
    }

    public static StatusResponse of(Boolean enabled, Integer flowCount, List<String> flows,
                                     Integer totalExecutions, String configFile) {
        return new StatusResponse(enabled, flowCount, flows, totalExecutions, configFile);
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Integer getFlowCount() {
        return flowCount;
    }

    public void setFlowCount(Integer flowCount) {
        this.flowCount = flowCount;
    }

    public List<String> getFlows() {
        return flows;
    }

    public void setFlows(List<String> flows) {
        this.flows = flows;
    }

    public Integer getTotalExecutions() {
        return totalExecutions;
    }

    public void setTotalExecutions(Integer totalExecutions) {
        this.totalExecutions = totalExecutions;
    }

    public String getConfigFile() {
        return configFile;
    }

    public void setConfigFile(String configFile) {
        this.configFile = configFile;
    }
}