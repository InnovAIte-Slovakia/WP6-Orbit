package sk.innovaite.orbit.controller.dto;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

@JsonPropertyOrder({"response", "model"})
public class LlmChatResponse {
    private String response;
    private String model;

    public LlmChatResponse() {}

    public LlmChatResponse(String response, String model) {
        this.response = response;
        this.model = model;
    }

    public static LlmChatResponse of(String response, String model) {
        return new LlmChatResponse(response, model);
    }

    public String getResponse() {
        return response;
    }

    public void setResponse(String response) {
        this.response = response;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }
}