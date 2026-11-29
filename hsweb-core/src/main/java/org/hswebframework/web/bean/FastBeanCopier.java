package org.hswebframework.web.bean;

import com.google.common.collect.Maps;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.beanutils.BeanUtilsBean;
import org.apache.commons.beanutils.ConvertUtilsBean;
import org.apache.commons.beanutils.PropertyUtilsBean;
import org.hswebframework.ezorm.core.Extendable;
import org.hswebframework.utils.time.DateFormatter;
import org.hswebframework.web.dict.EnumDict;
import org.hswebframework.web.proxy.Proxy;
import org.hswebframework.web.utils.DynamicArrayList;
import org.springframework.core.MethodParameter;
import org.springframework.core.ResolvableType;
import org.springframework.util.ClassUtils;
import org.springframework.util.CollectionUtils;
import org.springframework.util.NumberUtils;
import org.springframework.util.ReflectionUtils;

import java.beans.Introspector;
import java.beans.PropertyDescriptor;
import java.beans.Transient;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * @author zhouhao
 * @since 3.0
 */
@Slf4j
public final class FastBeanCopier {
    private static final Map<CacheKey, Copier> CACHE = new ConcurrentHashMap<>();

    private static final Map<CacheKey, RecordCopier> RECORD_CACHE = new ConcurrentHashMap<>();

    private static final PropertyUtilsBean propertyUtils = new PropertyUtilsBean();

    private static final ConvertUtilsBean convertUtils = BeanUtilsBean.getInstance().getConvertUtils();

    private static final Map<Class<?>, Class<?>> wrapperClassMapping = new HashMap<>();

    @SuppressWarnings("all")
    public static final Class[] EMPTY_CLASS_ARRAY = new Class[0];

    private static BeanFactory BEAN_FACTORY;

    public static final DefaultConverter DEFAULT_CONVERT;

    public static void setBeanFactory(BeanFactory beanFactory) {
        BEAN_FACTORY = beanFactory;
        DEFAULT_CONVERT.setBeanFactory(beanFactory);
    }

    public static BeanFactory getBeanFactory() {
        return BEAN_FACTORY;
    }

    static {
        // 访问器扩展仅作用于 copier，避免改变全局 BeanUtils 的属性规则。
        propertyUtils.addBeanIntrospector(context -> {
            Class<?> type = context.getTargetClass();
            for (Method method : type.getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.isBridge()) {
                    continue;
                }
                if (method.getName().startsWith("set") && method.getParameterCount() == 1) {
                    String name = Introspector.decapitalize(method.getName().substring(3));
                    PropertyDescriptor property = context.getPropertyDescriptor(name);
                    // 链式 setter 必须与 getter 类型一致，避免重载选择依赖反射方法顺序。
                    if (property != null
                        && property.getReadMethod() != null
                        && property.getWriteMethod() == null
                        && property.getReadMethod().getReturnType() == method.getParameterTypes()[0]) {
                        context.addPropertyDescriptor(new PropertyDescriptor(name, property.getReadMethod(), method));
                    }
                    continue;
                }
                if (method.getParameterCount() != 0
                    || method.getReturnType() == void.class
                    || context.hasProperty(method.getName())) {
                    continue;
                }
                // 仅补充同名且类型匹配的 fluent 方法对，保留标准 JavaBean 属性的优先级。
                Method setter = ClassUtils.getMethodIfAvailable(type, method.getName(), method.getReturnType());
                if (setter != null && !Modifier.isStatic(setter.getModifiers())) {
                    context.addPropertyDescriptor(new PropertyDescriptor(method.getName(), method, setter));
                }
            }
        });
        wrapperClassMapping.put(byte.class, Byte.class);
        wrapperClassMapping.put(short.class, Short.class);
        wrapperClassMapping.put(int.class, Integer.class);
        wrapperClassMapping.put(float.class, Float.class);
        wrapperClassMapping.put(double.class, Double.class);
        wrapperClassMapping.put(char.class, Character.class);
        wrapperClassMapping.put(boolean.class, Boolean.class);
        wrapperClassMapping.put(long.class, Long.class);
        BEAN_FACTORY = new BeanFactory() {
            @Override
            @SneakyThrows
            @SuppressWarnings("all")
            public <T> T newInstance(Class<T> beanType) {
                return beanType == Map.class ? (T) new HashMap<>() : beanType.newInstance();
            }
        };
        DEFAULT_CONVERT = new DefaultConverter();
        DEFAULT_CONVERT.setBeanFactory(BEAN_FACTORY);
    }

    @SuppressWarnings("all")
    public static Set<String> include(String... inculdeProperties) {
        return new HashSet<String>(Arrays.asList(inculdeProperties)) {
            @Override
            public boolean contains(Object o) {
                return !super.contains(o);
            }
        };
    }

    public static Object getProperty(Object source, String key) {
        if (source instanceof Map) {
            return ((Map<?, ?>) source).get(key);
        }
        SingleValueMap<Object, Object> map = new SingleValueMap<>();
        getCopier(source, map, true).copy(source, map, include(key), DEFAULT_CONVERT);
        return map.getValue();
    }

    public static <T, S> T copy(S source, T target, String... ignore) {
        return copy(source, target, DEFAULT_CONVERT, ignore);
    }

    public static <T, S> T copy(S source, Supplier<T> target, String... ignore) {
        return copy(source, target.get(), DEFAULT_CONVERT, ignore);
    }

    @SneakyThrows
    public static <T, S> T copy(S source, Class<T> target, String... ignore) {
        if (Throwable.class.isAssignableFrom(target)) {
            Set<String> ignored = ignore == null || ignore.length == 0
                ? Collections.emptySet() : new HashSet<>(Arrays.asList(ignore));
            return copyToThrowable(source, target, DEFAULT_CONVERT, ignored);
        }
        if (target.isRecord()) {
            return copyToRecord(source, target, DEFAULT_CONVERT, ignore);
        }
        return copy(source, target.newInstance(), DEFAULT_CONVERT, ignore);
    }

    public static <T, S> T copy(S source, T target, Converter converter, String... ignore) {
        return copy(source, target, converter, (ignore == null || ignore.length == 0) ? Collections.emptySet() : new HashSet<>(Arrays.asList(ignore)));
    }

    public static <T, S> T copy(S source, T target, Set<String> ignore) {
        return copy(source, target, DEFAULT_CONVERT, ignore);
    }

    @SuppressWarnings("all")
    public static <T, S> T copy(S source, T target, Converter converter, Set<String> ignored) {
        Set<String> ignore = ignored == null ? Collections.emptySet() : ignored;
        if (target instanceof Throwable) {
            // 异常的消息等属性不能通过 setter 修改，返回转换后的异常。
            return (T) copyToThrowable(source, getUserClass(target), converter, ignore);
        }
        if (target != null && getUserClass(target).isRecord()) {
            // record 不可变，无法写入已存在实例；这里按组件名重新构造并返回新实例。
            return (T) copyToRecord(source, (Class) getUserClass(target), converter, ignore);
        }
        if (source instanceof Throwable && target instanceof Map) {
            ExceptionConverterHolder.INSTANCE.toMap((Throwable) source, (name, supplier) -> {
                if (!ignore.contains(name)) {
                    Object value = supplier.get();
                    if (value != null) {
                        Object converted = converter.convert(value, Object.class, EMPTY_CLASS_ARRAY);
                        if (converted != null) {
                            ((Map) target).put(name, converted);
                        }
                    }
                }
            });
            return target;
        }
        if (source instanceof Map && target instanceof Map) {
            if (CollectionUtils.isEmpty(ignore)) {
                ((Map) target).putAll(((Map) source));
            } else {
                ((Map) source)
                    .forEach((k, v) -> {
                        if (!ignore.contains(k)) {
                            ((Map) target).put(k, v);
                        }
                    });
            }
            return target;
        }

        getCopier(source, target, true)
            .copy(source, target, ignore, converter);
        return target;
    }

    private static <T> T copyToThrowable(Object source, Class<T> target, Converter converter, Set<String> ignore) {
        if (source instanceof Map && !CollectionUtils.isEmpty(ignore)) {
            source = Maps.filterKeys((Map<?, ?>) source, name -> !ignore.contains(name));
        }
        return converter.convert(source, target, EMPTY_CLASS_ARRAY);
    }

    private static class ExceptionConverterHolder {
        private static final ExceptionConverter INSTANCE = ServiceLoader
            .load(ExceptionConverter.class)
            .findFirst()
            .orElseGet(DefaultExceptionConverter::new);
    }

    static <T, S> T copyToRecord(S source, Class<T> target, Converter converter, String... ignore) {
        Set<String> ignored = (ignore == null || ignore.length == 0)
            ? Collections.emptySet()
            : new HashSet<>(Arrays.asList(ignore));
        return copyToRecord(source, target, converter, ignored);
    }

    @SuppressWarnings("unchecked")
    static <T, S> T copyToRecord(S source, Class<T> target, Converter converter, Set<String> ignore) {
        return (T) getRecordCopier(getUserClass(source), target)
            .copy(source, ignore == null ? Collections.emptySet() : ignore, converter);
    }

    private static RecordCopier getRecordCopier(Class<?> source, Class<?> target) {
        CacheKey key = createCacheKey(source, target);
        return RECORD_CACHE.computeIfAbsent(key, k -> createRecordCopier(k.sourceType, k.targetType));
    }

    private static RecordCopier createRecordCopier(Class<?> source, Class<?> target) {
        String method = "public Object copy(Object s, java.util.Set ignore, " +
            "org.hswebframework.web.bean.Converter converter){\n" +
            "try{\n\t" +
            createRecordCopierCode(source, target) +
            "}catch(RuntimeException e){\n" +
            "\tthrow e;\n" +
            "}catch(Exception e){\n" +
            "\tthrow new UnsupportedOperationException(e.getMessage(), e);" +
            "\n}\n" +
            "\n}";
        try {
            @SuppressWarnings("all")
            Proxy<RecordCopier> proxy = Proxy
                .create(RecordCopier.class, new Class[]{source, target});
            addGenericFields(proxy, target, createRecordProperty(target));
            proxy.addMethod(method);
            return proxy.newInstance();
        } catch (Exception e) {
            log.error("创建record copy代理对象失败:\n{}", method, e);
            throw new UnsupportedOperationException(e.getMessage(), e);
        }
    }

    static Class<?> getUserClass(Object object) {
        // 单属性读取使用独立的 copier，不应用 Map 导出时的属性过滤。
        if (object instanceof SingleValueMap) {
            return SingleValueMap.class;
        }
        if (object instanceof Map) {
            return Map.class;
        }
        Class<?> type = ClassUtils.getUserClass(object);

        if (java.lang.reflect.Proxy.isProxyClass(type)) {
            Class<?>[] interfaces = type.getInterfaces();
            return interfaces[0];
        }

        return type;
    }

    public static Copier getCopier(Object source, Object target, boolean autoCreate) {
        Class<?> sourceType = getUserClass(source);
        Class<?> targetType = getUserClass(target);
        CacheKey key = createCacheKey(sourceType, targetType);
        if (autoCreate) {
            return CACHE.computeIfAbsent(key, k -> createCopier(k.sourceType, k.targetType));
        } else {
            return CACHE.get(key);
        }

    }

    private static CacheKey createCacheKey(Class<?> source, Class<?> target) {
        return new CacheKey(source, target);
    }

    public static Copier createCopier(Class<?> source, Class<?> target) {
        String sourceName = source.getName();
        String tartName = target.getName();
        if (sourceName.startsWith("package ")) {
            sourceName = sourceName.substring("package ".length());
        }
        if (tartName.startsWith("package ")) {
            tartName = tartName.substring("package ".length());
        }
        boolean targetIsExtendable = Extendable.class.isAssignableFrom(target);
        boolean sourceIsExtendable = Extendable.class.isAssignableFrom(source);
        boolean targetIsMap = Map.class.isAssignableFrom(target);
        boolean sourceIsMap = Map.class.isAssignableFrom(source);

        String method = "public void copy(Object s, Object t, java.util.Set ignore, " +
            "org.hswebframework.web.bean.Converter converter){\n" +
            "try{\n\t" +
            sourceName + " $$__source=(" + sourceName + ")s;\n\t" +
            tartName + " $$__target=(" + tartName + ")t;\n\t" +
            createCopierCode(source, target) +
            "}catch(Throwable e){\n" +
            "\tthrow e;" +
            "\n}\n" +
            "\n}";
        try {
            @SuppressWarnings("all")
            Proxy<Copier> proxy = Proxy
                .create(Copier.class, new Class[]{source, target});
            if (!targetIsMap) {
                addGenericFields(proxy, target, createProperty(target, true));
            }
            proxy.addMethod(method);
            Copier copier = proxy.newInstance();
            if (sourceIsExtendable && targetIsMap) {
                copier = new ExtendableToMapCopier(copier);
            } else if (sourceIsMap && targetIsExtendable) {
                copier = new MapToExtendableCopier(copier);
            } else if (sourceIsExtendable) {
                copier = new ExtendableToBeanCopier(copier);
            }
            return copier;
        } catch (Exception e) {
            log.error("创建bean copy 代理对象失败:\n{}", method, e);
            throw new UnsupportedOperationException(e.getMessage(), e);
        }
    }

    private static Map<String, ClassProperty> createProperty(Class<?> type, boolean forWrite) {

        if (type.isRecord()) {
            return createRecordProperty(type);
        }

        List<String> fieldNames = Arrays
            .stream(type.getDeclaredFields())
            .map(Field::getName)
            .collect(Collectors.toList());

        return Stream.of(propertyUtils.getPropertyDescriptors(type))
                     .filter(property -> !property
                         .getName()
                         .equals("class") && property.getReadMethod() != null
                         && !Modifier.isStatic(property.getReadMethod().getModifiers())
                         // 源对象只读取属性；不能因其没有 setter 而丢失只读数据。
                         && (!forWrite || property.getWriteMethod() != null))
                     .map(property -> new BeanClassProperty(type, property))
                     //让字段有序
                     .sorted(Comparator.comparing(property -> fieldNames.indexOf(property.name)))
                     .collect(Collectors.toMap(ClassProperty::getName, Function.identity(), (k, k2) -> k, LinkedHashMap::new));

    }

    private static Map<String, ClassProperty> createRecordProperty(Class<?> type) {
        return Arrays.stream(type.getRecordComponents())
                     .map(RecordClassProperty::new)
                     .collect(Collectors.toMap(ClassProperty::getName,
                                               Function.identity(),
                                               (k, k2) -> k,
                                               LinkedHashMap::new));
    }

    private static Map<String, ClassProperty> createMapProperty(Map<String, ClassProperty> template) {
        return template
            .values()
            .stream()
            .map(classProperty -> new MapClassProperty(classProperty.name))
            .collect(Collectors.toMap(ClassProperty::getName, Function.identity(), (k, k2) -> k, LinkedHashMap::new));
    }

    private static String createRecordCopierCode(Class<?> source, Class<?> target) {
        Map<String, ClassProperty> sourceProperties = Map.class.isAssignableFrom(source)
            ? createMapProperty(createRecordProperty(target))
            : createProperty(source, false);
        String sourceTypeName = getTypeName(source);
        String targetTypeName = getTypeName(target);
        boolean sourceIsMap = Map.class.isAssignableFrom(source);
        StringBuilder code = new StringBuilder();
        code.append(sourceTypeName).append(" $$__source=(").append(sourceTypeName).append(")s;\n\t");

        RecordComponent[] components = target.getRecordComponents();
        List<String> constructorArgs = new ArrayList<>(components.length);
        for (RecordComponent component : components) {
            String name = component.getName();
            Class<?> type = component.getType();
            String typeName = getTypeName(type);
            String varName = "$$__component" + constructorArgs.size();
            code.append(typeName).append(" ").append(varName).append("=").append(defaultValueCode(type)).append(";\n\t");
            code.append("if(!ignore.contains(\"").append(name).append("\")){\n\t\t");

            ClassProperty sourceProperty = sourceProperties.get(name);
            if (sourceProperty == null) {
                code.append("// source property not found, keep default value.\n\t");
                code.append("}\n\t");
                constructorArgs.add(varName);
                continue;
            }

            String valueExpression = sourceIsMap
                ? "$$__source.get(\"" + name + "\")"
                : "$$__source." + sourceProperty.getReadMethod();
            if (sourceProperty.isPrimitive()) {
                valueExpression = wrapperClassMapping
                    .get(sourceProperty.getType())
                    .getName() + ".valueOf(" + valueExpression + ")";
            }
            String generic = component.getGenericType() != type ? "$$__type_" + name
                : getTypeName(type) + ".class,org.hswebframework.web.bean.FastBeanCopier.EMPTY_CLASS_ARRAY";
            boolean needsGenericConversion = component.getGenericType() != type
                && ClassProperty.requiresGenericConversion(type, resolvePropertyType(target, name), sourceProperty.genericType);
            code.append("Object $$__value=(Object)(").append(valueExpression).append(");\n\t\t");
            code.append("if($$__value!=null){\n\t\t\t");
            if (needsGenericConversion) {
                code.append(varName).append("=").append(convertValueCode(type, generic)).append(";\n\t\t");
            } else {
                code.append("if(").append(directAssignableCode(type, "$$__value")).append("){\n\t\t\t");
                code.append(varName).append("=").append(castValueCode(type, "$$__value")).append(";\n\t\t\t");
                code.append("}else{\n\t\t\t");
                code.append(varName).append("=").append(convertValueCode(type, generic)).append(";\n\t\t\t");
                code.append("}\n\t\t");
            }
            code.append("}\n\t");
            code.append("}\n\t");
            constructorArgs.add(varName);
        }
        code.append("return new ").append(targetTypeName).append("(")
            .append(String.join(",", constructorArgs))
            .append(");\n");
        return code.toString();
    }

    private static void addGenericFields(Proxy<?> proxy, Class<?> target, Map<String, ClassProperty> properties) {
        for (String name : properties.keySet()) {
            if (resolvePropertyType(target, name).getType() instanceof Class<?>) {
                continue;
            }
            proxy.addField("private static final org.springframework.core.ResolvableType $$__type_" + name
                + "=org.hswebframework.web.bean.FastBeanCopier.resolvePropertyType("
                + getTypeName(target) + ".class,\"" + name + "\");");
        }
    }

    public static ResolvableType resolvePropertyType(Class<?> target, String name) {
        if (target.isRecord()) {
            for (RecordComponent component : target.getRecordComponents()) {
                if (component.getName().equals(name)) {
                    return ResolvableType.forType(component.getGenericType());
                }
            }
        }
        for (PropertyDescriptor property : propertyUtils.getPropertyDescriptors(target)) {
            if (property.getName().equals(name) && property.getWriteMethod() != null) {
                return ResolvableType.forMethodParameter(property.getWriteMethod(), 0, target);
            }
        }
        return ResolvableType.NONE;
    }

    private static String createCopierCode(Class<?> source, Class<?> target) {
        Map<String, ClassProperty> sourceProperties = null;

        Map<String, ClassProperty> targetProperties = null;

        boolean targetIsExtendable = Extendable.class.isAssignableFrom(target);
        boolean sourceIsExtendable = Extendable.class.isAssignableFrom(source);
        boolean targetIsMap = Map.class.isAssignableFrom(target);
        boolean sourceIsMap = Map.class.isAssignableFrom(source);
        //源类型为Map
        if (sourceIsMap) {
            if (!targetIsMap) {
                targetProperties = createProperty(target, true);
                sourceProperties = createMapProperty(targetProperties);

            }
        } else if (targetIsMap) {
            sourceProperties = createProperty(source, false);
            if (target != SingleValueMap.class) {
                sourceProperties.values().removeIf(property -> property.isTransient(source));
            }
            targetProperties = createMapProperty(sourceProperties);
        } else {
            targetProperties = createProperty(target, true);
            sourceProperties = createProperty(source, false);
        }
        if (sourceProperties == null || targetProperties == null) {
            throw new UnsupportedOperationException("不支持的类型,source:" + source + " target:" + target);
        }
        StringBuilder code = new StringBuilder();

        for (ClassProperty sourceProperty : sourceProperties.values()) {
            ClassProperty targetProperty = targetProperties.get(sourceProperty.getName());
            if (targetProperty == null) {
                //复制到拓展对象
                if (targetIsExtendable && !sourceIsExtendable && !sourceIsMap) {
                    code.append("if(!ignore.contains(\"").append(sourceProperty.getName()).append("\")){\n\t");
                    code.append(sourceProperty.generateVar("$$__value")).append("=$$__source.")
                        .append(sourceProperty.getReadMethod()).append(";\n");
                    if (!sourceProperty.isPrimitive()) {
                        code.append("if($$__value!=null){\n");
                    }
                    code.append("\t\t((org.hswebframework.ezorm.core.Extendable)$$__target).setExtension(")
                        .append("\"").append(sourceProperty.name).append("\",")
                        .append("$$__value")
                        .append(");");
                    if (!sourceProperty.isPrimitive()) {
                        code.append("\n\t}");
                    }
                    code.append("\n}\n");
                }
                continue;
            }
            code.append("if(!ignore.contains(\"").append(sourceProperty.getName()).append("\")){\n\t");
            code.append(sourceProperty.generateVar("$$__value")).append("=$$__source.")
                .append(sourceProperty.getReadMethod()).append(";\n");
            if (!sourceProperty.isPrimitive()) {
                code.append("if($$__value!=null){\n");
            }
            code.append(targetProperty.generateVar(targetProperty.getName())).append("=")
                .append(sourceProperty.generateGetter(target, targetProperty.getType()))
                .append(";\n");

            if (!targetProperty.isPrimitive()) {
                code.append("\tif(").append(sourceProperty.getName()).append("!=null){\n");
            }
            code
                .append("\t$$__target.")
                .append(targetProperty.generateSetter(targetProperty.getType(), sourceProperty.getName()))
                .append(";\n");
            if (!targetProperty.isPrimitive()) {
                code.append("\t}\n");
            }
            if (!sourceProperty.isPrimitive()) {
                code.append("\t}\n");
            }
            code.append("}\n");
        }
        return code.toString();
    }

    static abstract class ClassProperty {

        @Getter
        protected String name;

        @Getter
        protected String readMethodName;

        @Getter
        protected String writeMethodName;

        @Getter
        protected BiFunction<Class<?>, Class<?>, String> getter;

        @Getter
        protected BiFunction<Class<?>, String, String> setter;

        @Getter
        protected Class<?> type;

        @Getter
        protected Class<?> beanType;

        protected ResolvableType genericType = ResolvableType.NONE;

        protected boolean transientProperty;

        public boolean isTransient(Class<?> sourceType) {
            Field field = ReflectionUtils.findField(sourceType, name);
            return transientProperty || field != null && Modifier.isTransient(field.getModifiers());
        }

        public String getReadMethod() {
            return readMethodName + "()";
        }

        public String generateVar(String name) {
            return getTypeName().concat(" ").concat(name);
        }

        public String getTypeName() {
            return getTypeName(type);
        }

        public String getTypeName(Class<?> type) {
            String targetTypeName = type.getName();
            if (type.isArray()) {
                targetTypeName = getTypeName(type.getComponentType()) + "[]";
            }
            return targetTypeName;
        }

        public boolean isPrimitive() {
            return isPrimitive(getType());
        }

        public boolean isPrimitive(Class<?> type) {
            return type.isPrimitive();
        }

        public boolean isWrapper() {
            return isWrapper(getType());
        }

        public boolean isWrapper(Class<?> type) {
            return wrapperClassMapping.containsValue(type);
        }

        protected Class<?> getPrimitiveType(Class<?> type) {
            return wrapperClassMapping.entrySet().stream()
                                      .filter(entry -> entry.getValue() == type)
                                      .map(Map.Entry::getKey)
                                      .findFirst()
                                      .orElse(null);
        }

        protected Class<?> getWrapperType() {
            return wrapperClassMapping.get(type);
        }

        protected String castWrapper(String getter) {
            return getWrapperType().getSimpleName().concat(".valueOf(").concat(getter).concat(")");
        }

        public BiFunction<Class<?>, Class<?>, String> createGetterFunction() {

            return (targetBeanType, targetType) -> {
                String getterCode = "$$__value";

                ResolvableType propertyType = resolvePropertyType(targetBeanType, name);
                boolean hasGeneric = propertyType != ResolvableType.NONE
                    && !(propertyType.getType() instanceof Class<?>);
                String convertSource = targetType == getType() && targetType.isArray()
                    ? getterCode + ".clone()" : getterCode;
                String convert = "converter.convert((Object)(" + (isPrimitive() ? castWrapper(getterCode) : convertSource) + "),"
                    + (hasGeneric ? "$$__type_" + name : getTypeName(targetType)
                    + ".class,org.hswebframework.web.bean.FastBeanCopier.EMPTY_CLASS_ARRAY") + ")";
                StringBuilder convertCode = new StringBuilder();

                if (targetType != getType()) {
                    if (isPrimitive(targetType)) {
                        boolean sourceIsWrapper = isWrapper();
                        Class<?> targetWrapperClass = wrapperClassMapping.get(targetType);

                        Class<?> sourcePrimitive = getPrimitiveType(getType());
                        //目标字段是基本数据类型,源字段是包装器类型
                        // source.getField().intValue();
                        if (sourceIsWrapper) {
                            convertCode
                                .append(getterCode)
                                .append(".")
                                .append(sourcePrimitive.getName())
                                .append("Value()");
                        } else {
                            //类型不一致，调用convert转换
                            convertCode.append("((").append(targetWrapperClass.getName())
                                       .append(")")
                                       .append(convert)
                                       .append(").")
                                       .append(targetType.getName())
                                       .append("Value()");
                        }

                    } else if (isPrimitive()) {
                        boolean targetIsWrapper = isWrapper(targetType);
                        //源字段类型为基本数据类型，目标字段为包装器类型
                        if (targetIsWrapper) {
                            convertCode.append(targetType.getName())
                                       .append(".valueOf(")
                                       .append(getterCode)
                                       .append(")");
                        } else {
                            convertCode.append("(").append(targetType.getName())
                                       .append(")(")
                                       .append(convert)
                                       .append(")");
                        }
                    } else {
                        convertCode.append("(").append(getTypeName(targetType))
                                   .append(")(")
                                   .append(convert)
                                   .append(")");
                    }
                } else {
                    // 已兼容的属性沿用引用/clone；泛型数组和未解析变量仍交给转换上下文。
                    boolean needsGenericConversion = hasGeneric
                        && requiresGenericConversion(targetType, propertyType, genericType);
                    boolean useClone = Cloneable.class.isAssignableFrom(targetType) && !needsGenericConversion;
                    if (useClone) {
                        try {
                            convertCode
                                .append("(")
                                .append(getTypeName())
                                .append(")")
                                .append(getterCode)
                                .append(".clone()");
                        } catch (Exception e) {
                            convertCode.append(getterCode);
                        }
                    } else if (needsGenericConversion) {
                        convertCode.append("(").append(getTypeName()).append(")").append(convert);
                    } else {
                        convertCode.append("(").append(getTypeName()).append(")").append(getterCode);
                    }

                }
//                if (!isPrimitive()) {
//                    return getterCode + "!=null?" + convertCode.toString() + ":null";
//                }
                return convertCode.toString();
            };
        }

        private static boolean requiresGenericConversion(Class<?> type, ResolvableType target, ResolvableType source) {
            return type.isArray() || !hasResolvedType(target) || !hasResolvedType(source)
                || !target.isAssignableFrom(source);
        }

        private static boolean hasResolvedType(ResolvableType type) {
            if (type == null || type == ResolvableType.NONE || type.hasUnresolvableGenerics()) {
                return false;
            }
            Type value = type.getType();
            if (!(value instanceof TypeVariable<?>)) {
                return true;
            }
            if (!(type.getSource() instanceof MethodParameter parameter)) {
                return false;
            }
            ResolvableType context = ResolvableType.forClass(parameter.getContainingClass());
            // 根 TypeVariable 的上界不是本次实际绑定，沿声明类的参数追到具体类型。
            while (value instanceof TypeVariable<?> variable) {
                if (!(variable.getGenericDeclaration() instanceof Class<?> owner)) {
                    return false;
                }
                int index = Arrays.asList(owner.getTypeParameters()).indexOf(variable);
                ResolvableType resolved = context.as(owner).getGeneric(index);
                if (resolved == ResolvableType.NONE || resolved.hasUnresolvableGenerics()
                    || resolved.getType().equals(value)) {
                    return false;
                }
                value = resolved.getType();
            }
            return true;
        }

        public BiFunction<Class<?>, String, String> createSetterFunction(Function<String, String> settingNameSupplier) {
            return (sourceType, paramGetter) -> settingNameSupplier.apply(paramGetter);
        }

        public String generateGetter(Class<?> targetBeanType, Class<?> targetType) {
            return getGetter().apply(targetBeanType, targetType);
        }

        public String generateSetter(Class<?> targetType, String getter) {
            return getSetter().apply(targetType, getter);
        }
    }

    static class BeanClassProperty extends ClassProperty {
        public BeanClassProperty(Class<?> sourceType, PropertyDescriptor descriptor) {
            type = descriptor.getPropertyType();
            transientProperty = Boolean.TRUE.equals(descriptor.getValue("transient"));
            readMethodName = descriptor.getReadMethod().getName();
            writeMethodName = descriptor.getWriteMethod() == null ? null : descriptor.getWriteMethod().getName();

            getter = createGetterFunction();
            setter = createSetterFunction(paramGetter -> {
                if (writeMethodName == null) {
                    throw new UnsupportedOperationException("Property is read-only: " + descriptor.getName());
                }
                return writeMethodName + "(" + paramGetter + ")";
            });
            name = descriptor.getName();
            beanType = descriptor.getReadMethod().getDeclaringClass();
            genericType = ResolvableType.forMethodReturnType(descriptor.getReadMethod(), sourceType);

        }
    }

    static class RecordClassProperty extends ClassProperty {
        public RecordClassProperty(RecordComponent component) {
            type = component.getType();
            Transient annotation = component.getAccessor().getAnnotation(Transient.class);
            transientProperty = annotation != null && annotation.value();
            readMethodName = component.getAccessor().getName();
            writeMethodName = null;

            getter = createGetterFunction();
            setter = createSetterFunction(paramGetter -> {
                throw new UnsupportedOperationException("Record property is read-only: " + component.getName());
            });
            name = component.getName();
            beanType = component.getDeclaringRecord();
            genericType = ResolvableType.forType(component.getGenericType());
        }
    }

    static class MapClassProperty extends ClassProperty {
        public MapClassProperty(String name) {
            type = Object.class;
            this.name = name;
            this.readMethodName = "get";
            this.writeMethodName = "put";

            this.getter = createGetterFunction();
            this.setter = createSetterFunction(paramGetter -> "put(\"" + name + "\"," + paramGetter + ")");
            beanType = Map.class;
        }

        @Override
        public String getReadMethod() {
            return "get(\"" + name + "\")";
        }

        @Override
        public String getReadMethodName() {
            return "get(\"" + name + "\")";
        }
    }


    private static String getTypeName(Class<?> type) {
        if (type.isArray()) {
            return getTypeName(type.getComponentType()) + "[]";
        }
        return type.getName();
    }

    private static String defaultValueCode(Class<?> type) {
        if (!type.isPrimitive()) {
            return "null";
        }
        if (type == boolean.class) {
            return "false";
        }
        if (type == char.class) {
            return "(char)0";
        }
        if (type == byte.class) {
            return "(byte)0";
        }
        if (type == short.class) {
            return "(short)0";
        }
        if (type == long.class) {
            return "0L";
        }
        if (type == float.class) {
            return "0F";
        }
        if (type == double.class) {
            return "0D";
        }
        return "0";
    }

    private static String castValueCode(Class<?> type, String value) {
        if (!type.isPrimitive()) {
            return "(" + getTypeName(type) + ")" + value;
        }
        Class<?> wrapper = wrapperClassMapping.get(type);
        return "((" + wrapper.getName() + ")" + value + ")." + type.getName() + "Value()";
    }

    private static String convertValueCode(Class<?> type, String generic) {
        String converted = "converter.convert($$__value," + generic + ")";
        if (!type.isPrimitive()) {
            return "(" + getTypeName(type) + ")" + converted;
        }
        Class<?> wrapper = wrapperClassMapping.get(type);
        return "((" + wrapper.getName() + ")" + converted + ")." + type.getName() + "Value()";
    }

    private static String directAssignableCode(Class<?> type, String value) {
        Class<?> directType = type.isPrimitive()
            ? wrapperClassMapping.get(type)
            : type;
        return value + " instanceof " + getTypeName(directType);
    }

    public static final class DefaultConverter implements Converter {
        private BeanFactory beanFactory = BEAN_FACTORY;

        public void setBeanFactory(BeanFactory beanFactory) {
            this.beanFactory = beanFactory;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T convert(Object source, ResolvableType targetType) {
            if (source == null) {
                return null;
            }
            Class<?> targetClass = targetType.toClass();
            if (targetClass.isInstance(source) && !requiresGenericBinding(targetType)) {
                return (T) source;
            }
            if (targetType.isArray()) {
                ResolvableType component = targetType.getComponentType();
                Collection<?> values = sourceCollection(source);
                Object array = Array.newInstance(component.toClass(), values.size());
                int index = 0;
                for (Object value : values) {
                    Array.set(array, index++, convert(value, component));
                }
                return (T) array;
            }
            if (!targetType.hasGenerics()) {
                return targetClass.isInstance(source) ? (T) source
                    : (T) convert(source, targetClass, EMPTY_CLASS_ARRAY);
            }
            if (targetClass.isInstance(source)
                && !Collection.class.isAssignableFrom(targetClass)
                && !Map.class.isAssignableFrom(targetClass)
                && !hasGenericProperties(targetClass)) {
                return (T) source;
            }
            org.apache.commons.beanutils.Converter registered = convertUtils.lookup(targetClass);
            if (registered != null) {
                return (T) registered.convert(targetClass, source);
            }
            if (Collection.class.isAssignableFrom(targetClass)) {
                Collection<Object> result = (Collection<Object>) newCollection(targetClass);
                ResolvableType element = targetType.as(Collection.class).getGeneric(0);
                for (Object value : sourceCollection(source)) {
                    result.add(convert(value, element));
                }
                return (T) result;
            }
            if (Map.class.isAssignableFrom(targetClass)) {
                Map<?, ?> original = source instanceof Map<?, ?> map ? map : convert(source, Map.class, EMPTY_CLASS_ARRAY);
                ResolvableType mapType = targetType.as(Map.class);
                ResolvableType keyType = mapType.getGeneric(0);
                ResolvableType valueType = mapType.getGeneric(1);
                Map<Object, Object> compatible = requiresGenericBinding(keyType)
                    ? Maps.newLinkedHashMapWithExpectedSize(original.size())
                    : newMap(original, keyType.toClass());
                Map<Object, Object> result = targetClass.isInstance(compatible) ? compatible
                    : (Map<Object, Object>) beanFactory.newInstance(targetClass);
                original.forEach((key, value) -> result.put(convert(key, keyType), convert(value, valueType)));
                return (T) result;
            }
            // 泛型 Bean/record 的字段类型变量在本次目标类型中解析，不进入全局缓存。
            Converter contextual = new Converter() {
                @Override
                public <R> R convert(Object value, Class<R> type, Class[] generics) {
                    return DefaultConverter.this.convert(value, type, generics);
                }

                @Override
                public <R> R convert(Object value, ResolvableType propertyType) {
                    ResolvableType resolved = propertyType.getSource() instanceof MethodParameter parameter
                        ? ResolvableType.forMethodParameter(parameter, targetType)
                        : ResolvableType.forType(propertyType.getType(), targetType);
                    return DefaultConverter.this.convert(value, resolved);
                }
            };
            return targetClass.isRecord()
                ? (T) copyToRecord(source, targetClass, contextual, Collections.emptySet())
                : (T) copy(source, beanFactory.newInstance(targetClass), contextual);
        }

        private boolean requiresGenericBinding(ResolvableType type) {
            return type.isArray() ? requiresGenericBinding(type.getComponentType()) : type.hasGenerics();
        }

        private boolean hasGenericProperties(Class<?> type) {
            if (type.isRecord()) {
                return Arrays.stream(type.getRecordComponents())
                    .anyMatch(component -> !(component.getGenericType() instanceof Class<?>));
            }
            for (PropertyDescriptor property : propertyUtils.getPropertyDescriptors(type)) {
                Method setter = property.getWriteMethod();
                if (setter != null && !(setter.getGenericParameterTypes()[0] instanceof Class<?>)) {
                    return true;
                }
            }
            return false;
        }

        private Collection<?> sourceCollection(Object source) {
            if (source instanceof Collection<?> collection) {
                return collection;
            }
            if (source.getClass().isArray()) {
                return new DynamicArrayList(source);
            }
            if (source instanceof Map<?, ?> map) {
                return map.values();
            }
            return source instanceof String text ? Arrays.asList(text.split("[,]")) : Collections.singletonList(source);
        }

        public Collection<?> newCollection(Class<?> targetClass) {

            if (targetClass == List.class || targetClass == Collection.class) {
                return new ArrayList<>();
            } else if (targetClass == ConcurrentHashMap.KeySetView.class) {
                return ConcurrentHashMap.newKeySet();
            } else if (targetClass == Set.class) {
                return new HashSet<>();
            } else if (targetClass == Queue.class) {
                return new LinkedList<>();
            } else {
                try {
                    return (Collection<?>) targetClass.getConstructor().newInstance();
                } catch (Exception e) {
                    throw new UnsupportedOperationException("不支持的类型:" + targetClass, e);
                }
            }
        }

        @Override
        @SuppressWarnings("all")
        @SneakyThrows
        public <T> T convert(Object source, Class<T> targetClass, Class[] genericType) {
            if (source == null) {
                return null;
            }
            if (Throwable.class.isAssignableFrom(targetClass)) {
                if (targetClass.isInstance(source)) {
                    return (T) source;
                }
                if (!(source instanceof Map)) {
                    throw new IllegalArgumentException("Cannot convert value to exception: " + targetClass.getName());
                }
                Throwable restored = ExceptionConverterHolder.INSTANCE.fromMap(
                    (Map<String, ?>) source, (Class<? extends Throwable>) targetClass);
                if (!targetClass.isInstance(restored)) {
                    throw new UnsupportedOperationException("Exception converter returned an incompatible value for "
                                                                + targetClass.getName());
                }
                return (T) restored;
            }
            ClassDescription target = ClassDescriptions.getDescription(targetClass);

            if (target.isEnumType()) {
                if (source instanceof EnumDict) {
                    Object val = (T) ((EnumDict) source).getValue();
                    if (targetClass.isInstance(val)) {
                        return ((T) val);
                    }
                    return convert(val, targetClass, genericType);
                }
            }
            if (targetClass == String.class || targetClass == CharSequence.class) {
                if (source instanceof Date) {
                    // TODO: 18-4-16 自定义格式
                    return (T) DateFormatter.toString(((Date) source), "yyyy-MM-dd HH:mm:ss");
                }
                return (T) String.valueOf(source);
            }
            if (targetClass == Object.class) {
                return (T) source;
            }
            if (targetClass == Date.class) {
                if (source instanceof String) {
                    T parsed = (T) DateFormatter.fromString((String) source);
                    if (parsed == null) {
                        return (T) converterByApache(Date.class, source);
                    }
                    return parsed;
                }
                if (source instanceof Number) {
                    return (T) new Date(((Number) source).longValue());
                }
                if (source instanceof Date) {
                    return (T) new Date(((Date) source).getTime());
                }
            }
            if (target.isCollectionType()) {
                Collection collection = newCollection(targetClass);
                Collection<?> sourceCollection = sourceCollection(source);
                //转换泛型
                if (genericType != null && genericType.length > 0 && genericType[0] != Object.class) {
                    for (Object sourceObj : sourceCollection) {
                        collection.add(convert(sourceObj, genericType[0], null));
                    }
                } else {
                    collection.addAll(sourceCollection);
                }
                return (T) collection;
            }
            if (target.isEnumType()) {
                if (target.isEnumDict()) {
                    String strVal = String.valueOf(source);
                    Object val = null;
                    for (Object anEnum : target.getEnums()) {
                        EnumDict dic = ((EnumDict) anEnum);
                        Enum e = ((Enum<?>) anEnum);
                        if (dic.eq(source) || e.name().equalsIgnoreCase(strVal)) {
                            val = (T) anEnum;
                            break;
                        }
                    }
                    if (val == null) {
                        return null;
                    }
                    if (targetClass.isInstance(val)) {
                        return ((T) val);
                    }
                    return convert(val, targetClass, genericType);
                }
                String strSource = String.valueOf(source);
                for (Object e : target.getEnums()) {
                    Enum t = ((Enum<?>) e);
                    if ((t.name().equalsIgnoreCase(strSource)
                        || Objects.equals(String.valueOf(t.ordinal()), strSource))) {
                        return (T) e;
                    }
                }

                log.warn("无法将:{}转为枚举:{}",
                         source,
                         targetClass,
                         new ClassCastException(source + "=>" + targetClass));
                return null;
            }
            //转换为数组
            if (target.isArrayType()) {
                Class<?> componentType = targetClass.getComponentType();

                List<?> val = convert(source, List.class, new Class[]{componentType});
                int size = val.size();

                Object array = Array.newInstance(componentType, size);
                for (int i = 0; i < size; i++) {
                    Array.set(array, i, val.get(i));
                }
                return (T) array;
            }
            if (target.isNumber()) {
                if (source instanceof String) {
                    return (T) NumberUtils.parseNumber(String.valueOf(source), (Class) targetClass);
                }
                if (source instanceof Date) {
                    source = ((Date) source).getTime();
                }
            }
            try {
                org.apache.commons.beanutils.Converter converter = convertUtils.lookup(targetClass);
                if (null != converter) {
                    return converter.convert(targetClass, source);
                }
                if (targetClass.isRecord()) {
                    return copyToRecord(source, targetClass, this, Collections.emptySet());
                }

                //快速复制map
                if (targetClass == Map.class) {
                    if (source instanceof Map) {
                        Map<?, ?> original = (Map<?, ?>) source;
                        if (genericType != null && genericType.length >= 2
                            && (genericType[0] != Object.class || genericType[1] != Object.class)) {
                            Map<Object, Object> result = newMap(original, genericType[0]);
                            original.forEach((key, value) -> result.put(
                                convertMapElement(key, genericType[0]), convertMapElement(value, genericType[1])));
                            return (T) result;
                        }
                        return (T) copyMap(original);
                    }
                    if (source instanceof Collection) {
                        Map<Object, Object> map = new LinkedHashMap<>();
                        int i = 0;
                        for (Object o : ((Collection<?>) source)) {
                            if (genericType.length >= 2) {
                                map.put(convert(i++, genericType[0], EMPTY_CLASS_ARRAY), convert(o, genericType[1], EMPTY_CLASS_ARRAY));
                            } else {
                                map.put(i++, o);
                            }
                        }
                        return (T) map;

                    }
                    ClassDescription sourType = ClassDescriptions.getDescription(source.getClass());
                    return (T) copy(source, Maps.newHashMapWithExpectedSize(sourType.getFieldSize()));
                }

                return copy(source, beanFactory.newInstance(targetClass), this);
            } catch (Exception e) {
                log.warn("复制类型{}->{}失败", targetClass, e);
                throw e;
            }
//            return null;
        }

        private Object convertMapElement(Object value, Class<?> type) {
            // 保持浅复制语义；只还原实际与泛型不符的结构值，不重建已有 DTO。
            return value == null || type.isInstance(value) ? value : convert(value, type, EMPTY_CLASS_ARRAY);
        }

        private Map<Object, Object> newMap(Map<?, ?> source, Class<?> keyType) {
            if (source instanceof TreeMap<?, ?> sorted) {
                // 比较器只适用于原键域。键转换后，Map 目标按原迭代顺序接收，不能沿用原比较器。
                Set<?> keys = source.keySet();
                // null 不参与转换；至少需要一个非空键样本才能确认比较器的键域。
                if (keyType == Object.class
                    || keys.stream().anyMatch(Objects::nonNull)
                        && keys.stream().allMatch(key -> key == null || keyType.isInstance(key))) {
                    return new TreeMap<>((Comparator<Object>) sorted.comparator());
                }
                return Maps.newLinkedHashMapWithExpectedSize(source.size());
            }
            if (source instanceof ConcurrentHashMap) {
                return new ConcurrentHashMap<>(source.size());
            }
            if (source instanceof LinkedHashMap) {
                return Maps.newLinkedHashMapWithExpectedSize(source.size());
            }
            return Maps.newHashMapWithExpectedSize(source.size());
        }

        private Map<?, ?> copyMap(Map<?, ?> map) {
            if (map instanceof TreeMap) {
                return new TreeMap<>((SortedMap<?, ?>) map);
            }

            if (map instanceof LinkedHashMap) {
                return new LinkedHashMap<>(map);
            }

            if (map instanceof ConcurrentHashMap) {
                return new ConcurrentHashMap<>(map);
            }

            return new HashMap<>(map);
        }

        private Object converterByApache(Class<?> targetClass, Object source) {
            org.apache.commons.beanutils.Converter converter = convertUtils.lookup(targetClass);
            if (null != converter) {
                return converter.convert(targetClass, source);
            }
            return null;
        }
    }

    @AllArgsConstructor
    public static class CacheKey {

        private final Class<?> sourceType;

        private final Class<?> targetType;

        @Override
        public boolean equals(Object obj) {
            if (!(obj instanceof CacheKey)) {
                return false;
            }
            CacheKey target = ((CacheKey) obj);
            return target.targetType == targetType && target.sourceType == sourceType;
        }

        public int hashCode() {
            int result = this.targetType != null ? this.targetType.hashCode() : 0;
            result = 31 * result + (this.sourceType != null ? this.sourceType.hashCode() : 0);
            return result;
        }
    }
}
