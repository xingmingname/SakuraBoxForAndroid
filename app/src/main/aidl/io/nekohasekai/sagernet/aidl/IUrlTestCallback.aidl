package io.nekohasekai.sagernet.aidl;

oneway interface IUrlTestCallback {
    void completed(int delay, String error);
}
