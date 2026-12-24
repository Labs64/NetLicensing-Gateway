package com.labs64.netlicensing.gateway.licensing;

/** Where and as whom to call NetLicensing. */
public record Account(String baseUrl, String apiKey) {

    @Override
    public String toString() {
        return "Account[baseUrl=" + baseUrl + ", apiKey=***]";
    }
}
