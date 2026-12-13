package sk.innovaite.orbit.controller.dto;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.List;

@JsonPropertyOrder({"activeModel", "models"})
public class ModelListResponse {
    private String activeModel;
    private List<String> models;

    public ModelListResponse() {}

    public ModelListResponse(String activeModel, List<String> models) {
        this.activeModel = activeModel;
        this.models = models;
    }

    public static ModelListResponse of(String activeModel, List<String> models) {
        return new ModelListResponse(activeModel, models);
    }

    public String getActiveModel() {
        return activeModel;
    }

    public void setActiveModel(String activeModel) {
        this.activeModel = activeModel;
    }

    public List<String> getModels() {
        return models;
    }

    public void setModels(List<String> models) {
        this.models = models;
    }
}