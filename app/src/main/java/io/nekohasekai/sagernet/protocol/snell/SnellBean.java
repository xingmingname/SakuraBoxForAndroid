package io.nekohasekai.sagernet.fmt.snell;

import androidx.annotation.NonNull;

import com.esotericsoftware.kryo.io.ByteBufferInput;
import com.esotericsoftware.kryo.io.ByteBufferOutput;

import java.util.Objects;

import io.nekohasekai.sagernet.fmt.AbstractBean;
import io.nekohasekai.sagernet.fmt.KryoConverters;

public final class SnellBean extends AbstractBean {
    public static final Creator<SnellBean> CREATOR = new CREATOR<SnellBean>() {
        @NonNull @Override public SnellBean newInstance() { return new SnellBean(); }
        @Override public SnellBean[] newArray(int size) { return new SnellBean[size]; }
    };

    public int version;
    public String psk = "";
    public String userkey = "";
    public boolean reuse;
    public String network = "";
    public String obfsMode = "";
    public String obfsHost = "";
    public String mode = "";

    @Override public void initializeDefaultValues() {
        // Do not substitute the SOCKS loopback address and port for required Snell fields.
        boolean missingAddress = serverAddress == null || serverAddress.trim().isEmpty();
        if (serverPort == null) serverPort = 0;
        super.initializeDefaultValues();
        if (missingAddress) serverAddress = finalAddress = "";
    }

    @Override public String network() {
        return network.isEmpty() ? super.network() : network;
    }

    @Override public void serialize(ByteBufferOutput output) {
        output.writeInt(0);
        super.serialize(output);
        output.writeInt(version);
        output.writeString(psk);
        output.writeString(userkey);
        output.writeBoolean(reuse);
        output.writeString(network);
        // Keep both branches locally when users switch versions in the editor.
        output.writeString(obfsMode);
        output.writeString(obfsHost);
        output.writeString(mode);
    }

    @Override public void deserialize(ByteBufferInput input) {
        if (input.readInt() != 0) throw new IllegalArgumentException("Unsupported Snell bean version");
        super.deserialize(input);
        version = input.readInt();
        psk = Objects.requireNonNull(input.readString(), "Invalid Snell string");
        userkey = Objects.requireNonNull(input.readString(), "Invalid Snell string");
        reuse = input.readBoolean();
        network = Objects.requireNonNull(input.readString(), "Invalid Snell string");
        obfsMode = Objects.requireNonNull(input.readString(), "Invalid Snell string");
        obfsHost = Objects.requireNonNull(input.readString(), "Invalid Snell string");
        mode = Objects.requireNonNull(input.readString(), "Invalid Snell string");
    }

    @NonNull @Override public SnellBean clone() {
        return KryoConverters.deserialize(new SnellBean(), KryoConverters.serialize(this));
    }
}
