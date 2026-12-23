package java.lang.invoke;

/**
 * 编译桩：android.jar 中没有 LambdaMetafactory，
 * 但 ECJ 以 -source 1.8 编译 lambda 时需要在 bootclasspath 里找到它的签名。
 * 运行时 lambda 会被 D8 脱糖成普通类，不会真正调用到这里。
 */
public final class LambdaMetafactory {

    private LambdaMetafactory() {
    }

    public static CallSite metafactory(MethodHandles.Lookup caller,
                                       String interfaceMethodName,
                                       MethodType factoryType,
                                       MethodType interfaceMethodType,
                                       MethodHandle implementation,
                                       MethodType dynamicMethodType) throws LambdaConversionException {
        throw new LambdaConversionException("stub");
    }

    public static CallSite altMetafactory(MethodHandles.Lookup caller,
                                          String interfaceMethodName,
                                          MethodType factoryType,
                                          Object... args) throws LambdaConversionException {
        throw new LambdaConversionException("stub");
    }
}
