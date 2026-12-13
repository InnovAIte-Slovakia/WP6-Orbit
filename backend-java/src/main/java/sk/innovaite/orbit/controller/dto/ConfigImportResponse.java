package sk.innovaite.orbit.controller.dto;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

@JsonPropertyOrder({"success", "message", "flowCount", "configFile", "importMode", "importedFrom"})
public class ConfigImportResponse {
    private Boolean success;
    private String message;
    private Integer flowCount;
    private String configFile;
    private String importMode;
    private String importedFrom;

    public ConfigImportResponse() {}

    public ConfigImportResponse(Boolean success, String message, Integer flowCount, String configFile) {
        this.success = success;
        this.message = message;
        this.flowCount = flowCount;
        this.configFile = configFile;
    }

    public static ConfigImportResponse success(String message, Integer flowCount, String configFile) {
        return new ConfigImportResponse(true, message, flowCount, configFile);
    }

    public static ConfigImportResponse success(String message, Integer flowCount, String configFile, String importMode) {
        ConfigImportResponse response = new ConfigImportResponse(true, message, flowCount, configFile);
        response.setImportMode(importMode);
        return response;
    }

    public static ConfigImportResponse success(String message, Integer flowCount, String configFile, String importMode, String importedFrom) {
        ConfigImportResponse response = success(message, flowCount, configFile, importMode);
        response.setImportedFrom(importedFrom);
        return response;
    }

    public static ConfigImportResponse error(String message) {
        return new ConfigImportResponse(false, message, null, null);
    }

    public Boolean getSuccess() {
        return success;
    }

    public void setSuccess(Boolean success) {
        this.success = success;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public Integer getFlowCount() {
        return flowCount;
    }

    public void setFlowCount(Integer flowCount) {
        this.flowCount = flowCount;
    }

    public String getConfigFile() {
        return configFile;
    }

    public void setConfigFile(String configFile) {
        this.configFile = configFile;
    }

    public String getImportMode() {
        return importMode;
    }

    public void setImportMode(String importMode) {
        this.importMode = importMode;
    }

    public String getImportedFrom() {
        return importedFrom;
    }

    public void setImportedFrom(String importedFrom) {
        this.importedFrom = importedFrom;
    }
}