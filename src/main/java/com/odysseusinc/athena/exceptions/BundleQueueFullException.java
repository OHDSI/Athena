package com.odysseusinc.athena.exceptions;

public class BundleQueueFullException extends RuntimeException {
    public BundleQueueFullException(int limit) {
        super("Bundle limit reached (" + limit + " queued or generating). Try again after one finishes.");
    }
}
