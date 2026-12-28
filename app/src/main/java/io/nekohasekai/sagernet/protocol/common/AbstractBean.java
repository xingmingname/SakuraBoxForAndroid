package io.nekohasekai.sagernet.fmt;

import androidx.annotation.NonNull;

import com.esotericsoftware.kryo.io.ByteBufferInput;
import com.esotericsoftware.kryo.io.ByteBufferOutput;

import org.jetbrains.annotations.NotNull;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

import io.nekohasekai.sagernet.ktx.NetsKt;
import moe.matsuri.nb4a.utils.JavaUtil;

public abstract class AbstractBean extends Serializable {

    public String serverAddress;
    public Integer serverPort;

    public String name;

    //

    public String customOutboundJson;
    public String customConfigJson;
    public Integer jsonMode;
    public Integer jsonLegacyMask;
    // Versioned protocol editor data, separate from user overrides preserved by subscription updates.
    public String protocolOptionsJson;

    //
    public transient String finalAddress;
    public transient int finalPort;

    public String displayName() {
        if (JavaUtil.isNotBlank(name)) {
            return name;
        } else {
            return displayAddress();
        }
    }

    public String displayAddress() {
        return NetsKt.wrapIPV6Host(serverAddress) + ":" + serverPort;
    }

    public String network() {
        return "tcp,udp";
    }

    public boolean canICMPing() {
        return true;
    }

    public boolean canTCPing() {
        return true;
    }

    public boolean canMapping() {
        return true;
    }

    @Override
    public void initializeDefaultValues() {
        if (JavaUtil.isNullOrBlank(serverAddress)) {
            serverAddress = "127.0.0.1";
        } else if (serverAddress.startsWith("[") && serverAddress.endsWith("]")) {
            serverAddress = NetsKt.unwrapIPV6Host(serverAddress);
        }
        if (serverPort == null) {
            serverPort = 1080;
        }
        if (name == null) name = "";

        finalAddress = serverAddress;
        finalPort = serverPort;

        if (customOutboundJson == null) customOutboundJson = "";
        if (customConfigJson == null) customConfigJson = "";
        if (protocolOptionsJson == null) protocolOptionsJson = "";
        if (jsonMode == null) jsonMode = 0;
        if (jsonLegacyMask == null) jsonLegacyMask = 0;
    }

    @Override
    public void serializeToBuffer(@NonNull ByteBufferOutput output) {
        writeTo(output, true);
    }

    private void writeTo(ByteBufferOutput output, boolean includeName) {
        serialize(output);

        output.writeInt(3);
        if (includeName) {
            output.writeString(name);
        }
        output.writeString(customOutboundJson);
        output.writeString(customConfigJson);
        output.writeString(protocolOptionsJson);
        output.writeInt(jsonMode == null ? 0 : jsonMode);
        output.writeInt(jsonLegacyMask == null ? 0 : jsonLegacyMask);
    }

    @Override
    public void deserializeFromBuffer(@NonNull ByteBufferInput input) {
        deserialize(input);

        int extraVersion = input.readInt();

        name = input.readString();
        customOutboundJson = input.readString();
        customConfigJson = input.readString();
        protocolOptionsJson = extraVersion >= 2 ? input.readString() : "";
        jsonMode = extraVersion >= 3 ? input.readInt() :
                (JavaUtil.isNotBlank(customOutboundJson) || JavaUtil.isNotBlank(customConfigJson) ? -1 : 0);
        jsonLegacyMask = extraVersion >= 3 ? input.readInt() :
                ((JavaUtil.isNotBlank(customOutboundJson) ? 1 : 0) | (JavaUtil.isNotBlank(customConfigJson) ? 2 : 0));
    }

    public void serialize(ByteBufferOutput output) {
        output.writeString(serverAddress);
        output.writeInt(serverPort);
    }

    public void deserialize(ByteBufferInput input) {
        serverAddress = input.readString();
        serverPort = input.readInt();
    }

    @NotNull
    @Override
    public abstract AbstractBean clone();

    // Equality ignores the display name without changing concurrent Room or Parcel writes.
    private byte[] comparisonBytes() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ByteBufferOutput buffer = new ByteBufferOutput(bytes)) {
            writeTo(buffer, false);
        }
        return bytes.toByteArray();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        return Arrays.equals(comparisonBytes(), ((AbstractBean) o).comparisonBytes());
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(comparisonBytes());
    }

    @NotNull
    @Override
    public String toString() {
        return getClass().getSimpleName() + " " + JavaUtil.gson.toJson(this);
    }
}
