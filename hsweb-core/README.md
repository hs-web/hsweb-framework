# 系统核心,通用工具等

### 国际化

`LocaleUtils.getSupportLocales()` 默认包含中文（`zh`）、英文（`en`）和日文（`ja`），可通过 JVM 参数 `-Dhsweb.locale.supports=...` 追加语言。该集合用于生成多语言数据，请求使用哪种语言仍由语言上下文决定。

框架的 `core`、`commons`、`authentication`、`authentication-default`、`dictionary` 五组消息资源均在对应模块的 `src/main/resources/i18n/{模块}/messages_ja.properties` 提供日语翻译，覆盖已有中英文键名的并集，并保留消息参数占位符。资源编码沿用各模块惯例，由 `hsweb-starter` 的 `I18nConfiguration` 使用 UTF-8 加载；`ja-JP` 通过语言回退使用 `ja` 资源。

## JSON 读写

日志、设置和认证默认直接使用 `Json.global()`，实例发现、注册和生命周期由 json-facade 负责。
Spring 应用通过 `json-facade-spring` 适配应用 ObjectMapper；命名规则、null、时间和字典行为
跟随该配置，不再维护框架内部的另一份默认 mapper。

```java
JsonMapper mapper = Json.global();
Map<String, Object> config = mapper.readAsMap("{\"enabled\":true}", Object.class);
List<Integer> ports = mapper.readAsList("[1883,8883]", Integer.class);
String json = mapper.write(config);
```

`readAsList` 指定元素类型，`readAsMap` 指定值类型并使用字符串键；嵌套泛型传入 `JsonType`。
动态结构可用 `mapper.readTree(json).asObject()` / `.asArray()`；高频固定类型可缓存完整 `JsonType` 后调用 `read`。

非 Spring 应用如需定制，应在首次使用前通过 `Json.registerGlobal(mapper)` 注册配置。
Spring 全局初始化前不要使用默认入口；ObjectMapper/customizer 构造中也不要反向依赖全局。
多个独立上下文关闭全局注册并显式传入各自 `JsonMapper`。模块元数据是一次性启动读取，
在 `ModuleUtils` 初始化内通过 facade builder 创建局部 mapper，不预占应用全局位置。
字典绑定复用 starter 的 Jackson 字典模块，脱离 starter 时由应用装配所需扩展。
需要业务自定义注解、Module 或字段规则时，应在装配层配置 Provider，再将 `JsonMapper` 传给组件。
现有 Jackson 注解继续由 Jackson2 处理；fastjson 专用注解不会自动转换为跨引擎规则。
`EnumDictJSONDeserializer` 和原生 `write` 入口仅供兼容，已弃用；Jackson 扩展使用
`EnumDictDeserializer`，普通读写使用 `JsonMapper`。兼容期仍依赖真实 fastjson，
不要同时引入提供 `com.alibaba.fastjson` 同名类的兼容包。


### bean 复制工具
`FastBeanCopier`类. 提供高效的bean复制.支持复杂结构,类型转换,集合泛型,支持bean到map,map到bean的复制.

原理: 使用工具类`Proxy`,通过`javassist`去动态构造一个类,通过原生的方式调用get set方法.而不是通过低效的反射.

```java
 //将source对象中的属性复制到target中.
 FastBeanCopier.copy(source,target);

 //将source对象中的属性复制到target中.不复制id字段
 FastBeanCopier.copy(source,target,"id");

```

#### 访问器支持

`FastBeanCopier` 支持标准 JavaBean 访问器、链式 setter（如 `getName()` / `Bean setName(String)`），以及同名的 fluent 方法对（如 `name()` / `Bean name(String)`，包括继承的方法）。扩展识别仅匹配公开实例方法，getter 返回类型必须与 setter 参数类型一致，避免重载选择依赖反射枚举顺序；已有标准 JavaBean 属性优先。源属性只需可读，只有标准 getter 的只读属性也可复制到 Map、可写 Bean 或 record；目标 Bean 属性仍需可写，不尝试修改只读属性。单独的 fluent 读取方法仍不作为属性识别，静态访问器及参数类型不匹配的方法对不参与复制。

实现位于 `hsweb-core/src/main/java/org/hswebframework/web/bean/FastBeanCopier.java`，使用独立的 `PropertyUtilsBean` 和内省扩展点，不修改全局 BeanUtils 配置，复用现有代码生成、类型转换和缓存。

`Converter.convert(value, ResolvableType)` 保留完整目标类型；默认转换器递归绑定 Map、集合和数组，
支持 `Map<String,List<Record>>` 及泛型 Bean/record 的类型变量。生成的 copier 缓存属性类型元信息，
不在每次复制时反射，也不新增全局类型注册表。旧 Class/Class[] 转换契约保留；
已有自定义 Converter 通过默认方法继续收到该契约，需要完整类型的自定义转换器可覆写新方法。
Map 的已匹配叶子保留原对象；转换嵌套泛型键时不复用原键域比较器。
完整类型转换仍使用已注册的 BeanUtils 转换器；没有泛型写入属性的兼容值直接保留。
容器和具有泛型属性的 Bean/record 继续绑定内部类型，不仅凭原始 Class 匹配跳过转换。
record 的值转换也优先使用已注册的 BeanUtils 转换器，未注册时才按组件调用规范构造器；转换器异常直接传播，不回退为默认组件值。
继承属性按声明 setter 的 MethodParameter 和完整实现类型绑定，保留父子类型变量的替换关系。
record 属性读取、值转换及规范构造器抛出的 RuntimeException 和 Error 原样传播；检查型异常仍包装为 UnsupportedOperationException 并保留 cause。

Bean 属性复制每次只读取一次实际参与复制的源属性，空值保持现有跳过写入的语义；include/ignore 排除的属性不读取，getter 抛出的异常继续传播。null 忽略集合与 null varargs 均视为无忽略项。Bean 转普通 Map 保持浅复制，嵌套的 Throwable 保留原引用，不自动展开、丢弃或转成字符串。

Bean/record 转 Map 时排除 `transient` 字段（包含继承字段）及 JavaBeans `java.beans.Transient` 标记的属性，排除发生在调用 getter 前，显式 include 也不会导出这些属性。`@Transient(false)` 不排除属性，但不能覆盖字段上的 `transient`。此规则不影响 Bean→Bean、Map→Bean、Bean→record、Map→Map 和 `getProperty` 按名称取值。

直接将 Throwable 转 Map（包括 `DEFAULT_CONVERT.convert(error, Map.class, ...)`）使用固定描述字段：`type` 为完整类名，`message` 为异常消息，`detail` 为含 cause/suppressed 的完整堆栈文本；`I18nSupportException` 另提供 `i18nCode`、`args`，`BusinessException` 另提供业务 `code`、`status`。参数保持浅复制及原类型；空值跳过，不再枚举异常的其他 getter 或携带原始 cause/suppressed/stackTrace 对象。include/ignore 在取值前应用，排除 detail 时不生成堆栈，值转换仍使用调用方的 Converter。Map 用于错误描述，异常的真实类型还原不依赖类名反射实例化。

目标声明为 Throwable 体系时，兼容的现成异常直接保留原引用；异常描述 Map 通过 `ExceptionConverter.fromMap` 受控恢复。默认实现要求非空字符串 type；识别 hsweb-core 中 I18nSupportException、BusinessException、NotFoundException、ValidationException 及其 NoStackTrace 类名，恢复为相应 NoStackTrace 实现。未知类型使用 `RemoteException`（BusinessException.NoStackTrace 子类）安全包装；通过 `RemoteExceptionMetadata` 保留远端 type/detail、发送端 message、国际化及业务字段，不按 type 任意加载类或解析 detail。恢复结果必须可赋值给目标声明；其余具体异常或 Error 声明需由 SPI 提供对应结果，否则明确报错。Object/Map 目标不因存在 type 字段而主动恢复。

ValidationException 的 details 以 property/message/detail 字段 Map 列表导出，恢复时保留字段错误及详情；details 中的业务值保持浅复制。已知异常固定的业务 code/status 若与描述冲突会明确拒绝，不静默丢失。鉴权等上层模块的异常由其 SPI 实现扩展，hsweb-core 不反向依赖这些模块。

还原支持本地 Object[] 与 JSON List 形式的 args，复制参数容器并保留参数值类型；status 必须是 int 范围内的整数。接收端无对应译文时原样回退发送端 message，不再把已经渲染的文案当作 MessageFormat 模板；普通本地异常的模板格式化和校验属性翻译保持原语义。ValidationException.Detail 可随异常参与 Java 序列化，业务参数和 detail 值仍须满足所用编码器的要求。恢复后的异常再次转 Map 时沿用原远端 type/detail，不生成本地替代栈；缺省字段保持缺省。`copy(map, Throwable.class)` 与 `copy(map, existingThrowable)` 采用同一恢复路径，后者返回新异常，调用方必须使用返回值；复制到普通 Bean/record 的异常字段也使用该转换规则。

可在 `META-INF/services/org.hswebframework.web.bean.ExceptionConverter` 注册自定义双向实现（`toMap` / `fromMap`）。首次异常转换时使用线程上下文 ClassLoader 发现的首个实现，每个运行环境应只注册一个；无实现时回退 `DefaultExceptionConverter`。实例按 copier 的 ClassLoader 复用，自定义实现应无状态或线程安全。toMap 按字段提供延迟 Supplier，由 copier 统一过滤、读取及转换；继承默认实现并覆盖 `getDetail(Throwable)` 可精简原始异常的栈，自定义栈处理需保留循环引用处理。携带 RemoteExceptionMetadata 的异常直接沿用远端 detail，不再调用此栈渲染方法。fromMap 应返回与目标声明兼容的异常，copier 拒绝 null 或不兼容的 SPI 返回值。

Map 泛型转换保持浅复制语义，仅转换与声明不符的键和值。TreeMap 的非空键样本均与目标键类型兼容时保留比较器，null 键不影响该判断；键类型转换后、空 Map 或仅含 null 键且目标声明了具体键类型时，目标 Map 保留原遍历顺序，不继承无法确认兼容的比较器。目标键类型为 Object 时键不转换，保留原比较器。

访问器回归由 `FastBeanCopierBeanTest`、`FastBeanCopierReadOnlyTest`、`FastBeanCopierReadOnceTest`、`FastBeanCopierTransientTest` 和 `FastBeanCopierTest` 覆盖，包括只读源属性、单次取值、导出排除规则、目标可写边界、不同访问器风格、继承泛型、忽略属性、record、全局配置隔离及静态访问器排除。`FastBeanCopierExceptionTest`、`FastBeanCopierExceptionRestoreTest`、`FastBeanCopierExceptionSpiTest` 及 `RemoteExceptionI18nTest` 覆盖异常描述、循环 cause、受控还原、JSON 往返、国际化回退和重译、值转换及双向 SPI 发现。

约定: 如果属性类实现了`Cloneable`接口,在复制的时候将调用`clone`方法.所以如果你实现了`Cloneable`接口,就必须重写`clone`方法并且为`public`修饰的.
源、目标属性的完整声明类型兼容且已解析时，非 Cloneable 属性保留既有引用，不要求额外的默认构造器或重建只读状态。
record 目标复用同一类型兼容判定，已兼容组件直接使用原值；Bean 与 record 来源遵循相同边界。
泛型数组及尚需绑定的类型变量仍进入转换上下文；不同泛型参数继续按目标类型还原。

泛型 Cloneable 属性在源、目标完整声明类型可赋值且没有未解析泛型时复用 clone；其余情况继续按完整目标类型绑定。已匹配且无需内部泛型绑定的数组保留原引用（包括 Map 键），泛型数组仍逐层还原内部类型。

### 异常诊断

`TraceSourceException.toString()` 在异常显示名称为空时（例如匿名类、局部类）回退到二进制类名，避免诊断和堆栈输出触发空指针；普通命名类继续使用原 canonical name，消息及 Operation/Source 格式保持不变。

### 数据字典

可通过枚举来定义数据字典,定义一个枚举,并实现`EnumDict`接口:
```java
@AllArgsConstructor
@Getter
@Dict(id="data-status") //定义一个id,默认为 DataStatusEnum.class.getSimpleName();
public enum DataStatusEnum implements EnumDict<Byte> {
    ENABLED((byte) 1, "正常"),
    DISABLED((byte) 0, "禁用"),
    LOCK((byte) -1, "锁定"),
    DELETED((byte) -10, "删除");

    private Byte value;

    private String text;
}
```

在实体类中使用:
```java
@Data
public class User  {
    private String id;
    
    //单选
    private DataStatusEnum status;
    
    //多选
    private DataStatusEnum[] statusArr;
}
```

作用: 
1. 当值为单选,在持久化到数据库时,将自动存储字典的value值. 因此数据库字段的类型应该与value字段的类型一致.
2. 当值为多选,并且枚举选项数量小于`64`个,则会将值进行位运算(`EnumDict.toBit`)后存储.在查询的时候也使用位运算进行查询.
因此数据库字段的类型应该为数字类型。
如: `where().in("statusArr",0,-1);` 则将生成sql : `where status_arr & {bit} != {bit}` 。
在java中可以通过`EnumDict`中的静态方法进行判断,如 `in` 和 `anyIn`. 
3. 当枚举选项数量大于等于`64`个的时候,需要自行实现存储和查询逻辑,可以使用中间表的方式,也可以使用hsweb自带的实现,模块:`hsweb-system/hsweb-system-dictionary`。

注意: 1,2的功能由`hsweb-commons-dao`模块去实现,如果你不没有使用hsweb自带的dao实现,可能无法使用此功能.

所有的字典都会注册到:`DictDefineRepository`,可通过此类去获取字典,以提供给前端或者其他地方使用.

`EnumDict.isEnabled()` 表示选项是否允许新选择，静态枚举默认 true。动态字典项通过已有 status（1 启用、0 禁用）实现；可通过 DictDefineRepository 统一读取，无需依赖字典内部 Service。该标志不改变字典值、ordinal、已有序列化或历史值解码，也不会自动在所有消费者中新增过滤。采用字段级稳定编码的消费者应自行保存映射，不将可变化的字典 ordinal 当作持久化位位置。

## ToString
``org.hswebframework.web.bean.ToString``提供了对Bean转为String的功能.包括字段脱敏(打码).

```java

@lombok.Getter
@lombok.Setter
public class MyEntity{
    
    //敏感字段,在ToString的时候会给字段打码.比如: 185*****234
    @org.hswebframework.web.bean.ToString.Ignore
    private String userPhone;
    
    public String toString(){
        return org.hswebframework.web.bean.ToString.toString(this);
    }
}

```
