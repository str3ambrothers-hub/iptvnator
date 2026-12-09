package org.tvshell.iptvnator.cast;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Dependency-free runner for the cast tests: every public {@code test*} method of the suites below. */
public final class CastTestMain {
    static final class AssertionFailed extends RuntimeException {
        private static final long serialVersionUID = 1L;

        AssertionFailed(String message) {
            super(message);
        }
    }

    static void assertEquals(String what, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionFailed(what + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }

    static void assertTrue(String what, boolean condition) {
        if (!condition) throw new AssertionFailed(what);
    }

    public static void main(String[] args) throws Exception {
        Class<?>[] suites = {UpnpCastTest.class};
        int passed = 0;
        List<String> failures = new ArrayList<String>();
        for (Class<?> suite : suites) {
            Object instance = suite.getDeclaredConstructor().newInstance();
            for (Method method : suite.getMethods()) {
                if (!method.getName().startsWith("test") || method.getParameterTypes().length != 0) continue;
                String name = suite.getSimpleName() + "." + method.getName();
                try {
                    method.invoke(instance);
                    passed++;
                    System.out.println("  ok   " + name);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    Throwable cause = e.getCause();
                    failures.add(name + ": " + cause);
                    System.out.println("  FAIL " + name + ": " + cause);
                }
            }
        }
        System.out.println(passed + " passed, " + failures.size() + " failed");
        if (!failures.isEmpty()) System.exit(1);
    }
}
