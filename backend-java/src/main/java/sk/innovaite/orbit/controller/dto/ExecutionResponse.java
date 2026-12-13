package sk.innovaite.orbit.controller.dto;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

@JsonPropertyOrder({"triggered", "flowName", "message"})
public class ExecutionResponse {
    private Boolean triggered;
    private String flowName;
    private String message;

    public ExecutionResponse() {}

    public ExecutionResponse(Boolean triggered, String flowName, String message) {
        this.triggered = triggered;
        this.flowName = flowName;
        this.message = message;
    }

    public static ExecutionResponse triggered(String flowName, String message) {
        return new ExecutionResponse(true, flowName, message);
    }

    public static ExecutionResponse failed(String flowName, String message) {
        return new ExecutionResponse(false, flowName, message);
    }

    public Boolean getTriggered() {
        return triggered;
    }

    public void setTriggered(Boolean triggered) {
        this.triggered = triggered;
    }

    public String getFlowName() {
        return flowName;
    }

    public void setFlowName(String flowName) {
        this.flowName = flowName;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }
}