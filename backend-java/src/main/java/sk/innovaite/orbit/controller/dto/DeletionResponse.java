package sk.innovaite.orbit.controller.dto;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

@JsonPropertyOrder({"deleted", "name", "message"})
public class DeletionResponse {
    private String name;
    private String message;

    public DeletionResponse() {}

    public DeletionResponse(String name, String message) {
        this.name = name;
        this.message = message;
    }

    public static DeletionResponse deleted(String name, String message) {
        return new DeletionResponse(name, message);
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }
}