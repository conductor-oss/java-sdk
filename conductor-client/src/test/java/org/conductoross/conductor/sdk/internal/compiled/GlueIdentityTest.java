/*
 * Copyright 2026 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package org.conductoross.conductor.sdk.internal.compiled;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The glue type names the code its glue tasks run, and a glue task no host polls does not wait forever. */
class GlueIdentityTest {

    public static class Tasks {
        @WorkerTask("gi_bill")
        public String bill(@InputParam("label") String label) {
            return label;
        }
    }

    /** Code the workflow calls, in a class of its own. */
    public static class Pricing {
        public static String label(String sku) {
            return sku.concat(":v1");
        }
    }

    public static class Priced {
        private final Tasks tasks;

        public Priced(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "gi_priced")
        public String run(@InputParam("sku") String sku) {
            return tasks.bill(Pricing.label(sku));
        }
    }

    @Test
    void aChangeToCodeTheWorkflowCallsChangesTheGlueType() throws Exception {
        String before = Compiler.hash(spec(new Build(false).loadClass(Priced.class.getName())));
        String again = Compiler.hash(spec(new Build(false).loadClass(Priced.class.getName())));
        String after = Compiler.hash(spec(new Build(true).loadClass(Priced.class.getName())));
        assertEquals(before, again, "the same code has the same hash");
        assertNotEquals(before, after, "a run started on one Pricing must not be served by another");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aGlueTaskNoHostPollsTimesOut() {
        Compiler.Compiled c = Compiler.compile(WorkflowSpec.of(Priced.class).get(0));
        int[] glue = {0};
        Entries.forEachEntry((List<Map<String, Object>>) c.definition.get("tasks"), e -> {
            if (c.glueType.equals(e.get("name"))) {
                Map<String, Object> td = (Map<String, Object>) e.get("taskDefinition");
                Object poll = td.get("pollTimeoutSeconds");
                assertTrue(poll instanceof Integer p && p > 0, td.toString());
                glue[0]++;
            }
        });
        assertTrue(glue[0] > 0, c.definition.toString());
    }

    private static WorkflowSpec spec(Class<?> type) {
        return WorkflowSpec.of(type).get(0);
    }

    /**
     * A build of {@link Priced} and {@link Pricing}: the second build changes only what Pricing returns. Every other
     * class comes from the test's own loader.
     */
    private static final class Build extends ClassLoader {
        private static final List<String> OWN = List.of(Priced.class.getName(), Pricing.class.getName());
        private final boolean changed;

        Build(boolean changed) {
            super(GlueIdentityTest.class.getClassLoader());
            this.changed = changed;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!OWN.contains(name)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    byte[] b = bytes(name);
                    c = defineClass(name, b, 0, b.length);
                }
                return c;
            }
        }

        @Override
        public URL getResource(String name) {
            return getParent().getResource(name);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            String className = name.endsWith(".class") ? name.substring(0, name.length() - 6).replace('/', '.') : name;
            if (!OWN.contains(className)) {
                return super.getResourceAsStream(name);
            }
            return new ByteArrayInputStream(bytes(className));
        }

        private byte[] bytes(String name) {
            byte[] original;
            try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                original = in.readAllBytes();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            if (!changed || !name.equals(Pricing.class.getName())) {
                return original;
            }
            ClassWriter w = new ClassWriter(0);
            new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, w) {
                @Override
                public MethodVisitor visitMethod(int access, String n, String d, String s, String[] e) {
                    return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, n, d, s, e)) {
                        @Override
                        public void visitLdcInsn(Object value) {
                            super.visitLdcInsn(":v1".equals(value) ? ":v2" : value);
                        }
                    };
                }
            }, 0);
            return w.toByteArray();
        }
    }
}
