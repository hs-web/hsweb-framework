package org.hswebframework.web.bean;

import org.springframework.core.ResolvableType;

@FunctionalInterface
public interface Converter {
    <T> T convert(Object source, Class<T> targetClass,Class[] genericType);

    @SuppressWarnings("unchecked")
    default <T> T convert(Object source, ResolvableType targetType) {
        Class<?>[] generics = new Class<?>[targetType.getGenerics().length];
        for (int i = 0; i < generics.length; i++) {
            generics[i] = targetType.getGeneric(i).resolve(Object.class);
        }
        return (T) convert(source, targetType.toClass(), generics);
    }
}
