package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.ContestPreset;
import com.bi1kbu.qsl.callsign.SharedContestPreset;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import run.halo.app.extension.Metadata;

class BackupJsonTest {
    @TempDir Path temp;

    @Test
    void haloExtensionRoundTripsWithUtf8AndMetadata() throws Exception {
        var design = new CardDesign();
        var metadata = new Metadata();
        metadata.setName("design-1");
        design.setMetadata(metadata);
        design.setImage(new CardImage("图片", "/图片"));
        Path file = temp.resolve("object.json");
        BackupJson.write(file, design);
        byte[] bytes = Files.readAllBytes(file);
        assertThat(new String(bytes, StandardCharsets.UTF_8)).contains("图片");
        assertThat(bytes[0]).isEqualTo((byte) '{');
        var restored = BackupJson.read(file, CardDesign.class);
        assertThat(restored.getMetadata().getName()).isEqualTo("design-1");
        assertThat(restored.getImage()).isEqualTo(design.getImage());
        assertThatThrownBy(() -> BackupJson.write(file, design)).isInstanceOf(Exception.class);
    }

    @Test
    void activityDefaultsAndLegacyActivitiesRoundTripWithoutInventingStoredSelections() throws Exception {
        var activity = new Activity();
        var candidates = new Activity.Candidates(List.of("Rig A", "Rig B"),
            List.of(), List.of(), List.of(), List.of(), List.of());
        activity.setDetails(new Activity.Details(null, null, null, null, null, false,
            candidates, new Activity.Defaults("Rig B", null, null, null, null, null)));
        Path file = temp.resolve("activity.json");
        BackupJson.write(file, activity);
        assertThat(BackupJson.read(file, Activity.class).details()).isEqualTo(activity.details());
        Path old = temp.resolve("legacy-activity.json");
        Files.writeString(old, "{\"details\":{\"template\":{\"myRig\":\"Old rig\"},\"deleted\":false}}", StandardCharsets.UTF_8);
        var restored = BackupJson.read(old, Activity.class);
        assertThat(restored.details().defaults()).isNull();
        assertThat(restored.details().regularPreset()).isNull();
        assertThat(restored.effectiveRegularPreset()).isEqualTo(ContestPreset.standardFields());
    }

    @Test
    void contestLayoutsAndSharedPresetRoundTripThroughNativeBackupMapper() throws Exception {
        var fixed = new ContestPreset.Field("通联模式", "MODE", ContestPreset.Type.SYSTEM,
            true, null, null, null, null, List.of(), -2L, "1/2");
        var preset = ContestPreset.validated(new ContestPreset(1, List.of(fixed, new ContestPreset.Field(
            "交换分区", "EXCHANGE_ZONE", ContestPreset.Type.CHOICE, true, "A", null, null, null,
            List.of("A", "B"), -2L, "1/4"), new ContestPreset.Field(
            "发射功率", "TX_PWR", ContestPreset.Type.NUMBER, false, "15", null, null, null,
            List.of(), null, null, true))));
        var activity = new Activity();
        activity.setDetails(new Activity.Details(null, null, null, null, null, false, null, null,
            Activity.Mode.CONTEST, null, preset));
        Path local = temp.resolve("contest-activity.json");
        BackupJson.write(local, activity);
        assertThat(BackupJson.read(local, Activity.class).details().contestPreset()).isEqualTo(preset);

        activity.setDetails(new Activity.Details(null, null, null, null, null, false, null, null,
            Activity.Mode.REGULAR, null, null, preset));
        Path regular = temp.resolve("regular-activity.json");
        BackupJson.write(regular, activity);
        assertThat(BackupJson.read(regular, Activity.class).effectiveRegularPreset()).isEqualTo(preset);

        var library = new SharedContestPreset();
        library.setSpec(new SharedContestPreset.Spec("共享预设", preset, false, "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        Path shared = temp.resolve("shared-preset.json");
        BackupJson.write(shared, library);
        assertThat(BackupJson.read(shared, SharedContestPreset.class).getSpec()).isEqualTo(library.getSpec());

        var old = temp.resolve("legacy-preset.json");
        Files.writeString(old, """
            {"version":1,"fields":[{"name":"备注","adifKey":"COMMENT","type":"TEXT","required":false}]}
            """, StandardCharsets.UTF_8);
        var legacy = BackupJson.read(old, ContestPreset.class);
        assertThat(legacy.fields().getFirst().row()).isNull();
        assertThat(legacy.fields().getFirst().width()).isNull();
        var roundTrip = temp.resolve("legacy-preset-round-trip.json");
        BackupJson.write(roundTrip, legacy);
        assertThat(Files.readString(roundTrip, StandardCharsets.UTF_8)).doesNotContain("\"row\"", "\"width\"");
    }

    @Test
    void rejectsUnknownFieldsTrailingValuesAndMalformedUtf8() throws Exception {
        Path file = temp.resolve("bad.json");
        Files.writeString(file, "{\"unexpected\":1}", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> BackupJson.read(file, CardDesign.class)).isInstanceOf(Exception.class);
        Files.writeString(file, "{} {}", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> BackupJson.read(file, CardDesign.class)).isInstanceOf(Exception.class);
        Files.write(file, new byte[] {'{', '"', (byte) 0xff, '"', ':', '0', '}'});
        assertThatThrownBy(() -> BackupJson.read(file, CardDesign.class)).isInstanceOf(Exception.class);
    }
    @Test
    void enforcesExactByteLimitOnReadAndWriteAndDeletesFailedOutput() throws Exception {
        Path file = temp.resolve("bounded.json");
        var value = java.util.Map.of("v", 1);
        BackupJson.write(file, value, 7);
        assertThat(Files.size(file)).isEqualTo(7);
        assertThat(BackupJson.read(file, Object.class, 7)).isEqualTo(value);
        assertThatThrownBy(() -> BackupJson.read(file, Object.class, 6)).isInstanceOf(java.io.IOException.class);
        Path tooSmall = temp.resolve("small.json");
        assertThatThrownBy(() -> BackupJson.write(tooSmall, value, 6)).isInstanceOf(java.io.IOException.class);
        assertThat(Files.exists(tooSmall)).isFalse();
        assertThatThrownBy(() -> BackupJson.write(file, value, 6)).isInstanceOf(java.io.IOException.class);
        assertThat(Files.size(file)).isEqualTo(7);
    }

    @Test
    void rejectsExcessiveJsonNestingAndNumberLength() throws Exception {
        Path file = temp.resolve("deep.json");
        Files.writeString(file, "[".repeat(501) + "0" + "]".repeat(501), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> BackupJson.read(file, Object.class)).isInstanceOf(java.io.IOException.class);
        Files.writeString(file, "1".repeat(1001), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> BackupJson.read(file, Object.class)).isInstanceOf(java.io.IOException.class);
    }

}
