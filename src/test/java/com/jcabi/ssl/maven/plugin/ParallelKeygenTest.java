/*
 * SPDX-FileCopyrightText: Copyright (c) 2012-2026 Yegor Bugayenko
 * SPDX-License-Identifier: MIT
 */
package com.jcabi.ssl.maven.plugin;

import java.io.File;
import java.lang.reflect.Field;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.maven.project.MavenProject;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/**
 * Parallel executions of {@link KeygenMojo}.
 * @since 0.5
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class ParallelKeygenTest {

    @Test
    @SuppressWarnings("PMD.UnitTestContainsTooManyAsserts")
    void bothProjectsReceiveTheTruststore(@TempDir final File dir) throws Exception {
        final MavenProject first = new MavenProject();
        final MavenProject second = new MavenProject();
        final File trust = new File(dir, "first-trust.jks");
        ParallelKeygenTest.parallel(
            ParallelKeygenTest.mojo(first, new File(dir, "first-key.jks"), trust),
            ParallelKeygenTest.mojo(
                second, new File(dir, "second-key.jks"), new File(dir, "second-trust.jks")
            )
        );
        MatcherAssert.assertThat(
            "first module must use the initialized truststore",
            first.getProperties().getProperty(Cacerts.TRUST),
            Matchers.equalTo(trust.getAbsolutePath())
        );
        MatcherAssert.assertThat(
            "second module must use the same truststore",
            second.getProperties().getProperty(Cacerts.TRUST),
            Matchers.equalTo(trust.getAbsolutePath())
        );
        MatcherAssert.assertThat(
            "second module must receive the truststore password",
            second.getProperties().getProperty(Cacerts.TRUST_PWD),
            Matchers.equalTo(Cacerts.STD_PWD)
        );
        MatcherAssert.assertThat(
            "truststore must contain the generated certificate",
            new Keytool(trust, Cacerts.STD_PWD).list(),
            Matchers.containsString("localhost")
        );
    }

    /**
     * Pause the first goal after it publishes the keystore password,
     * but before it imports the certificate into the truststore.
     * @param primary First goal
     * @param secondary Second goal
     * @throws Exception If execution fails
     */
    private static void parallel(final KeygenMojo primary, final KeygenMojo secondary)
        throws Exception {
        final Properties original = System.getProperties();
        final CountDownLatch active = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch started = new CountDownLatch(1);
        final Properties paused = new Properties() {
            private static final long serialVersionUID = 1L;

            @Override
            public Object setProperty(final String name, final String value) {
                final Object previous = super.setProperty(name, value);
                if (Keystore.KEY_PWD.equals(name)) {
                    active.countDown();
                    try {
                        if (!release.await(30L, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Truststore import was not released");
                        }
                    } catch (final InterruptedException err) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(err);
                    }
                }
                return previous;
            }
        };
        paused.putAll(original);
        paused.remove(Keystore.KEY);
        paused.remove(Keystore.KEY_PWD);
        paused.remove(Cacerts.TRUST);
        paused.remove(Cacerts.TRUST_PWD);
        final ExecutorService pool = Executors.newFixedThreadPool(2);
        System.setProperties(paused);
        try {
            final Future<Void> initial = pool.submit(() -> {
                primary.execute();
                return null;
            });
            Assertions.assertTrue(
                active.await(30L, TimeUnit.SECONDS), "First goal did not activate"
            );
            final Future<Void> following = pool.submit(() -> {
                started.countDown();
                secondary.execute();
                return null;
            });
            Assertions.assertTrue(
                started.await(30L, TimeUnit.SECONDS), "Second goal did not start"
            );
            try {
                following.get(3L, TimeUnit.SECONDS);
            } catch (final TimeoutException ignored) {
                // The second execution waits for the first to import the certificate.
            } finally {
                release.countDown();
            }
            initial.get(30L, TimeUnit.SECONDS);
            following.get(30L, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
            try {
                pool.awaitTermination(30L, TimeUnit.SECONDS);
            } finally {
                System.setProperties(original);
            }
        }
    }

    /**
     * Construct a goal with the file Maven would have injected.
     * @param project Project
     * @param key Keystore
     * @param trust Truststore
     * @return Goal
     * @throws Exception If injection fails
     */
    private static KeygenMojo mojo(final MavenProject project, final File key,
        final File trust) throws Exception {
        final KeygenMojo mojo = new KeygenMojo(
            project, new Keystore("changeit"), new Cacerts(trust)
        );
        final Field field = KeygenMojo.class.getDeclaredField("keystore");
        field.setAccessible(true);
        field.set(mojo, key);
        return mojo;
    }
}
