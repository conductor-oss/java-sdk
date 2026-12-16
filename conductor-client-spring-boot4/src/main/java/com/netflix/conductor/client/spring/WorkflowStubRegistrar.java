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
package com.netflix.conductor.client.spring;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.WorkflowStubs;
import org.springframework.aop.framework.autoproxy.AutoProxyUtils;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfigurationPackages;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.AnnotationBeanNameGenerator;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;

/**
 * Makes the bean of each workflow class its stub, so that wherever the class is injected, a call
 * of its {@code @Workflow} method starts an execution.
 *
 * <p>A workflow class that is a bean already keeps its object, for its {@code @WorkerTask} methods
 * to run on, but the object is not injected anywhere: calling its workflow method would run the
 * method in the caller, without Conductor. A {@code @Component}'s object is then the bean {@code
 * <name>.worker}, and the stub has its name. The object of a {@code @Bean} method keeps its name,
 * and the stub is {@code <name>.stub}; when the method returns a stub of its own, with another
 * timeout for instance, that one is injected.
 */
class WorkflowStubRegistrar implements BeanDefinitionRegistryPostProcessor {

    private static final String WORKER_SUFFIX = ".worker";
    private static final String STUB_SUFFIX = ".stub";

    private final Environment environment;

    WorkflowStubRegistrar(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
        ConfigurableListableBeanFactory beanFactory = (ConfigurableListableBeanFactory) registry;
        workflowTypes(beanFactory, environment).forEach((type, scanned) -> {
            boolean isBean = false;
            for (String name : beanFactory.getBeanNamesForType(type, true, false)) {
                // not the bean of a subclass, which is a workflow class of its own
                if (registry.containsBeanDefinition(name) && beanFactory.getType(name, false) == type) {
                    BeanDefinition object = registry.getBeanDefinition(name);
                    object.setAutowireCandidate(false);
                    if (object.getFactoryMethodName() != null) {
                        // Spring finds the bean of a @Bean method by the method's name, so it keeps it
                        registry.registerBeanDefinition(name + STUB_SUFFIX, stub(type, name));
                    } else {
                        registry.removeBeanDefinition(name);
                        registry.registerBeanDefinition(name + WORKER_SUFFIX, object);
                        registry.registerBeanDefinition(name, stub(type, null));
                    }
                    isBean = true;
                }
            }
            if (!isBean) {
                String name = AnnotationBeanNameGenerator.INSTANCE.generateBeanName(scanned, registry);
                registry.registerBeanDefinition(registry.isBeanNameInUse(name) ? type.getName() : name, stub(type, null));
            }
        });
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {}

    private static BeanDefinition stub(Class<?> type, String declared) {
        RootBeanDefinition definition = new RootBeanDefinition(StubFactory.class);
        definition.getConstructorArgumentValues().addIndexedArgumentValue(0, type);
        definition.getConstructorArgumentValues().addIndexedArgumentValue(1, declared);
        definition.setAttribute(FactoryBean.OBJECT_TYPE_ATTRIBUTE, type);
        // the class's @Scheduled, @EventListener, @Transactional and the like are for its object, not the stub
        definition.setSynthetic(true);
        definition.setAttribute(AutoProxyUtils.ORIGINAL_TARGET_CLASS_ATTRIBUTE, StubFactory.class);
        return definition;
    }

    /** Whether a bean is a stub made here, told without creating it. */
    static boolean isStub(BeanFactory beanFactory, String name) {
        return beanFactory.isTypeMatch(BeanFactory.FACTORY_BEAN_PREFIX + name, StubFactory.class);
    }

    /** The classes with {@code @Workflow} methods under the application's packages. */
    static Map<Class<?>, AnnotatedBeanDefinition> workflowTypes(
            ConfigurableListableBeanFactory beanFactory, Environment environment) {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false, environment);
        scanner.addIncludeFilter((reader, factory) ->
                reader.getAnnotationMetadata().hasAnnotatedMethods(Workflow.class.getName()));
        Map<Class<?>, AnnotatedBeanDefinition> types = new LinkedHashMap<>();
        for (String pkg : packages(beanFactory)) {
            for (BeanDefinition candidate : scanner.findCandidateComponents(pkg)) {
                types.put(ClassUtils.resolveClassName(candidate.getBeanClassName(), beanFactory.getBeanClassLoader()),
                        (AnnotatedBeanDefinition) candidate);
            }
        }
        return types;
    }

    static List<String> packages(BeanFactory beanFactory) {
        return AutoConfigurationPackages.has(beanFactory) ? AutoConfigurationPackages.get(beanFactory) : List.of();
    }

    /** Creates the stub of a workflow class when it is first injected. */
    static class StubFactory implements FactoryBean<Object> {

        private final Class<?> type;
        private final String declared;
        private final BeanFactory beanFactory;
        private final Environment environment;

        /** {@code declared} names the bean a {@code @Bean} method makes of this class; null when there is none. */
        StubFactory(Class<?> type, String declared, BeanFactory beanFactory, Environment environment) {
            this.type = type;
            this.declared = declared;
            this.beanFactory = beanFactory;
            this.environment = environment;
        }

        @Override
        public Object getObject() {
            if (declared != null && beanFactory.getBean(declared) instanceof WorkflowStubs.Stub own) {
                return own;
            }
            Conductor conductor = beanFactory.getBean(Conductor.class);
            String timeout = environment.getProperty("conductor.workflows.call-timeout");
            return timeout == null || timeout.isBlank()
                    ? conductor.workflowStub(type)
                    : conductor.workflowStub(type, DurationStyle.detectAndParse(timeout.trim()));
        }

        @Override
        public Class<?> getObjectType() {
            return type;
        }
    }
}
