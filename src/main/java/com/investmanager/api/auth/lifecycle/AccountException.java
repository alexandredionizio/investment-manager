package com.investmanager.api.auth.lifecycle;

public class AccountException extends RuntimeException {
    private final int status;
    public AccountException(int status, String message) { super(message); this.status = status; }
    public int status() { return status; }
}
