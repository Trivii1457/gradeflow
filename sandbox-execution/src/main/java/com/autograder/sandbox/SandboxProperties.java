package com.autograder.sandbox;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Sandbox limits, overridable via SANDBOX_* env vars. */
@ConfigurationProperties(prefix = "sandbox")
public class SandboxProperties implements InitializingBean {

    private String provider = "docker";
    private String railwayToken = "";
    private String railwayEnvironmentId = "";
    private String image = "gradeflow-python-sandbox";
    private int testSeconds = 5;
    private int totalSeconds = 50;
    private int maxResultBytes = 1048576;
    private String memory = "256m";
    private String memorySwap = "256m";
    private String cpus = "0.5";
    private int pidsLimit = 64;
    private boolean readOnly = true;
    private String tmpfs = "/tmp:rw,noexec,nosuid,size=64m";

    @Override
    public void afterPropertiesSet() {
        if (!provider.equals("docker") && !provider.equals("railway")) {
            throw new IllegalStateException("SANDBOX_PROVIDER must be 'docker' or 'railway', got '" + provider + "'");
        }
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getRailwayToken() {
        return railwayToken;
    }

    public void setRailwayToken(String railwayToken) {
        this.railwayToken = railwayToken;
    }

    public String getRailwayEnvironmentId() {
        return railwayEnvironmentId;
    }

    public void setRailwayEnvironmentId(String railwayEnvironmentId) {
        this.railwayEnvironmentId = railwayEnvironmentId;
    }

    public String getImage() {
        return image;
    }

    public void setImage(String image) {
        this.image = image;
    }

    public int getTestSeconds() {
        return testSeconds;
    }

    public void setTestSeconds(int testSeconds) {
        this.testSeconds = testSeconds;
    }

    public int getTotalSeconds() {
        return totalSeconds;
    }

    public void setTotalSeconds(int totalSeconds) {
        this.totalSeconds = totalSeconds;
    }

    public int getMaxResultBytes() {
        return maxResultBytes;
    }

    public void setMaxResultBytes(int maxResultBytes) {
        this.maxResultBytes = maxResultBytes;
    }

    public String getMemory() {
        return memory;
    }

    public void setMemory(String memory) {
        this.memory = memory;
    }

    public String getMemorySwap() {
        return memorySwap;
    }

    public void setMemorySwap(String memorySwap) {
        this.memorySwap = memorySwap;
    }

    public String getCpus() {
        return cpus;
    }

    public void setCpus(String cpus) {
        this.cpus = cpus;
    }

    public int getPidsLimit() {
        return pidsLimit;
    }

    public void setPidsLimit(int pidsLimit) {
        this.pidsLimit = pidsLimit;
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    public void setReadOnly(boolean readOnly) {
        this.readOnly = readOnly;
    }

    public String getTmpfs() {
        return tmpfs;
    }

    public void setTmpfs(String tmpfs) {
        this.tmpfs = tmpfs;
    }
}
