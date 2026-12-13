package sk.innovaite.orbit.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"success", "message", "data"})
public class GenericApiResponse {
    private Boolean success;
    private String message;
    private Object data;

    public GenericApiResponse() {}

    public GenericApiResponse(Boolean success, String message) {
        this.success = success;
        this.message = message;
    }

    public GenericApiResponse(Boolean success, String message, Object data) {
        this.success = success;
        this.message = message;
        this.data = data;
    }

    public static GenericApiResponse success(String message) {
        return new GenericApiResponse(true, message);
    }

    public static GenericApiResponse success(String message, Object data) {
        return new GenericApiResponse(true, message, data);
    }

    public static GenericApiResponse error(String message) {
        return new GenericApiResponse(false, message);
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

    public Object getData() {
        return data;
    }

    public void setData(Object data) {
        this.data = data;
    }
}