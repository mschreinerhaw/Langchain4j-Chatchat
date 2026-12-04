package com.chatchat.enterprise.auth;

public class Rejected extends RuntimeException {
    public Rejected(String message) {
        super(message);
    }
}
