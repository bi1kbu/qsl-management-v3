package com.bi1kbu.qsl.cardbuild;

import com.bi1kbu.qsl.QslStorage;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "CardBuildItem",
    plural = "cardbuilditems", singular = "cardbuilditem")
public class CardBuildItem extends AbstractExtension {
    public enum State { CREATED, SKIPPED }
    public record Spec(String taskId, int number) { }
    private Spec spec;
    private State state;
    private String cardId;
    private String reason;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public String getCardId() { return cardId; }
    public void setCardId(String value) { cardId = value; }
    public String getReason() { return reason; }
    public void setReason(String value) { reason = value; }
}
