package net.diexv.potionenchant.agent;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.invoke.MethodHandles.Lookup;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.HashSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import sun.misc.Unsafe;
import sun.reflect.ReflectionFactory;

/**
 * DiexvBase — 底层工具类。
 *
 * 提供：
 *   - Unsafe 实例获取
 *   - Lookup.IMPL_LOOKUP 获取
 *   - ClassLoader.defineClass1 的 MethodHandle
 *   - defineClassInPackage()：从 JAR 中读取字节码并定义到指定 ClassLoader
 *   - invoke()：反射调用任意方法（绕过模块限制）
 */
public class DiexvBase {
    public static final Unsafe UNSAFE = getUnsafe();
    public static final Lookup LOOKUP = getLookup();
    public static final MethodHandle ClassLoader_defineClass0;
    public static final MethodHandle ClassLoader_defineClass1;

    public static Unsafe getUnsafe() {
        try {
            Constructor<Unsafe> c = Unsafe.class.getDeclaredConstructor();
            c.setAccessible(true);
            return c.newInstance();
        } catch (Throwable e) {
            throwEx(e);
            return null;
        }
    }

    public static Lookup getLookup() {
        try {
            return (Lookup) ReflectionFactory.getReflectionFactory()
                    .newConstructorForSerialization(Lookup.class, Lookup.class.getDeclaredConstructor(Class.class, Class.class, int.class))
                    .newInstance(Object.class, null, -1);
        } catch (Exception e) {
            throwEx(e);
            return null;
        }
    }

    public static byte[] readAllBytes(InputStream is) {
        if (is == null) {
            return null;
        }

        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] data = new byte[4096];

            int bytesRead;
            while ((bytesRead = is.read(data, 0, data.length)) != -1) {
                buffer.write(data, 0, bytesRead);
            }

            buffer.flush();
            return buffer.toByteArray();
        } catch (Throwable e) {
            return null;
        }
    }

    public static String getJarPath(Class<?> clazz) {
        try {
            String name = clazz.getName().replace('.', '/') + ".class";

            for (ClassLoader loader : new HashSet<>(
                    Arrays.asList(
                            clazz.getClassLoader(), Thread.currentThread().getContextClassLoader(),
                            ClassLoader.getSystemClassLoader(), ClassLoader.getPlatformClassLoader()
                    )
            )) {
                if (loader != null) {
                    URL url = loader.getResource(name);
                    if (url != null) {
                        String decoded = URLDecoder.decode(url.getPath(), StandardCharsets.UTF_8);
                        return new File(decoded.substring(0, decoded.lastIndexOf(".jar") + 4)).getAbsolutePath();
                    }
                }
            }
        } catch (Throwable var8) {
        }

        try {
            String decoded = URLDecoder.decode(clazz.getProtectionDomain().getCodeSource().getLocation().getPath(), StandardCharsets.UTF_8);
            return new File(decoded.substring(0, decoded.lastIndexOf(".jar") + 4)).getAbsolutePath();
        } catch (Throwable e) {
            return "";
        }
    }

    public static byte[] getClassBytes(String jarPath, String className) {
        try {
            if (jarPath.isEmpty()) {
                return null;
            }

            try (JarFile jarFile = new JarFile(jarPath)) {
                String classPath = className.replace('.', '/') + ".class";
                JarEntry entry = jarFile.getJarEntry(classPath);
                if (entry == null) {
                    return null;
                }

                try (InputStream is = jarFile.getInputStream(entry)) {
                    return readAllBytes(is);
                }
            }
        } catch (Throwable e) {
            return null;
        }
    }

    public static Class<?> defineClass(ClassLoader loader, String name, byte[] buf) {
        try {
            return (Class) ClassLoader_defineClass1.invoke((ClassLoader) loader, (String) name, (byte[]) buf, (int) 0, (int) buf.length, (Void) null, (Void) null);
        } catch (Throwable e1) {
            try {
                return Class.forName(name);
            } catch (Exception e) {
                e1.addSuppressed(e);
                throwEx(e1);
                return null;
            }
        }
    }

    public static Class<?> defineClassInPackage(ClassLoader loader, Class<?> lookup, String name) {
        try {
            return defineClass(loader, name, getClassBytes(getJarPath(lookup), name));
        } catch (Throwable e) {
            throwEx(e);
            return null;
        }
    }

    public static Object invoke(Object target, String name, Object... args) {
        Class<?> klass = target instanceof Class ? (Class) target : target.getClass();
        Class<?>[] argTypes = new Class[args.length];

        for (int i = 0; i < args.length; i++) {
            argTypes[i] = args[i].getClass();
        }

        try {
            Method method = findMethod(klass, name, argTypes);
            MethodHandle methodHandle = LOOKUP.unreflect(method);
            if (target instanceof Class) {
                return methodHandle.invokeWithArguments(args);
            }

            Object[] combined = new Object[args.length + 1];
            combined[0] = target;
            System.arraycopy(args, 0, combined, 1, args.length);
            return methodHandle.invokeWithArguments(combined);
        } catch (Throwable e) {
            throwEx(e);
            return null;
        }
    }

    public static Method findMethod(Class<?> klass, String name, Class<?>... argTypes) {
        int argLen = argTypes.length;

        for (Class<?> current = klass; current != null; current = current.getSuperclass()) {
            for (Method m : current.getDeclaredMethods()) {
                if (m.getName().equals(name)) {
                    Class<?>[] declared = m.getParameterTypes();
                    if (declared.length == argLen) {
                        boolean match = true;

                        for (int i = 0; i < argLen; i++) {
                            Class<?> provided = argTypes[i];
                            if (provided != null && provided != Object.class && !declared[i].isAssignableFrom(provided)) {
                                match = false;
                                break;
                            }
                        }

                        if (match) {
                            return m;
                        }
                    }
                }
            }
        }

        throw new RuntimeException(new NoSuchMethodException(name));
    }

    @SuppressWarnings("unchecked")
    public static <T extends Throwable> void throwEx(Throwable t) throws T {
        throw (T) t;
    }

    static {
        try {
            ClassLoader_defineClass0 = LOOKUP.findStatic(
                    ClassLoader.class,
                    "defineClass0",
                    MethodType.methodType(
                            Class.class,
                            ClassLoader.class,
                            Class.class,
                            String.class,
                            byte[].class,
                            int.class,
                            int.class,
                            ProtectionDomain.class,
                            boolean.class,
                            int.class,
                            Object.class
                    )
            );
            ClassLoader_defineClass1 = LOOKUP.findStatic(
                    ClassLoader.class,
                    "defineClass1",
                    MethodType.methodType(Class.class, ClassLoader.class, String.class, byte[].class, int.class, int.class, ProtectionDomain.class, String.class)
            );
        } catch (Throwable e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}