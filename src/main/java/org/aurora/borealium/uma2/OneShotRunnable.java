package org.aurora.borealium.uma2;

/**
 * Idempotent one-shot {@link Runnable} wrapper kept outside the mixin package so mixins never
 * emit anonymous inner classes under {@code org.aurora.borealium.mixin.*}.
 */
public final class OneShotRunnable implements Runnable {
    private final Runnable delegate;
    private boolean ran;

    public OneShotRunnable(Runnable delegate) {
        this.delegate = delegate;
    }

    @Override
    public void run() {
        if (this.ran) {
            return;
        }
        this.ran = true;
        if (this.delegate != null) {
            this.delegate.run();
        }
    }
}
