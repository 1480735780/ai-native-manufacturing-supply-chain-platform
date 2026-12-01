package com.zeroone.star.project.s1.ledger;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <p>
 * 描述：账本 Mapper 的 SQL 静态守卫——不连库也能抓住三类真库才暴露的坑。
 * </p>
 *
 * <p>
 * 为什么要这个类：{@code updateByVersion} 曾把查询用的 {@code LOT_WHERE}（绑定 {@code #{k.*}}）
 * 直接复用到更新语句上，而更新方法的参数名是 {@code r}。单测用 Mockito 造假 Mapper，
 * 永远碰不到 SQL；只有真库才抛 {@code Parameter 'k' not found}。
 * 这里用反射读注解里的 SQL，把"占位符根名"和"@Param 名"对齐，离线就能拦住。
 * </p>
 *
 * <p>版权：&copy;01星球</p>
 *
 * @author S1
 * @version 1.0.0
 */
@DisplayName("账本 Mapper SQL 静态守卫")
class S1LedgerMapperSqlTest {

    /** 匹配 {@code #{k.warehouseCode}} / {@code #{prevVersion}} 的根名。 */
    private static final Pattern PARAM_ROOT = Pattern.compile("#\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*[.}]");

    @Test
    @DisplayName("每条 SQL 的 #{...} 根名都能对得上（@Param 名，或单参对象的属性名）")
    void everyPlaceholderHasMatchingParam() {
        List<String> problems = new ArrayList<>();
        for (Method method : S1LedgerMapper.class.getDeclaredMethods()) {
            List<String> sqls = sqlOf(method);
            if (sqls.isEmpty()) {
                continue;
            }
            Set<String> allowed = allowedRoots(method);
            for (String sql : sqls) {
                Matcher matcher = PARAM_ROOT.matcher(sql);
                while (matcher.find()) {
                    String root = matcher.group(1);
                    if (!allowed.contains(root)) {
                        problems.add(method.getName() + " 用到 #{" + root + "}，可用根名只有 " + allowed);
                    }
                }
            }
        }
        assertEquals(new ArrayList<String>(), problems, "存在占位符与参数名不匹配的 SQL");
    }

    /**
     * 合法根名 = 所有 {@code @Param} 名；若方法只有一个未注解的参数（如 {@code insertLedger(S1LedgerRecord)}），
     * 则该对象的属性名同样合法（MyBatis 对单参对象默认按属性取值）。
     */
    private static Set<String> allowedRoots(Method method) {
        Set<String> allowed = new LinkedHashSet<>(paramNamesOf(method));
        Class<?>[] types = method.getParameterTypes();
        if (allowed.isEmpty() && types.length == 1) {
            allowed.addAll(propertyNamesOf(types[0]));
        }
        return allowed;
    }

    private static Set<String> propertyNamesOf(Class<?> type) {
        Set<String> names = new LinkedHashSet<>();
        for (Field field : type.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                names.add(field.getName());
            }
        }
        return names;
    }

    @Test
    @DisplayName("SQL 不跨 schema、不写 zo_wms，流水表只有 INSERT")
    void sqlStaysInAgreedSchemaAndAppendOnly() {
        for (Method method : S1LedgerMapper.class.getDeclaredMethods()) {
            for (String sql : sqlOf(method)) {
                String lower = sql.toLowerCase();
                assertFalse(lower.contains("zo_wms"), method.getName() + " 不应写死 zo_wms：" + sql);
                assertFalse(lower.contains("${"), method.getName() + " 不允许 ${} 拼接：" + sql);
                if (lower.contains("s1_stock_reservation_ledger")) {
                    assertTrue(lower.contains("insert") || lower.contains("select"),
                            method.getName() + " 对流水表只允许 INSERT/SELECT：" + sql);
                }
            }
        }
    }

    @Test
    @DisplayName("余额查询必须带 FOR UPDATE，CAS 更新必须带 version 条件")
    void lockingAndCasAreNotOptional() {
        String selectForUpdate = sqlOf(method("selectForUpdate")).get(0).toUpperCase();
        assertTrue(selectForUpdate.contains("FOR UPDATE"), "锁读丢了 FOR UPDATE 就不再串行");

        String update = sqlOf(method("updateByVersion")).get(0);
        assertTrue(update.contains("version = #{prevVersion}"), "没有 version 条件就不是 CAS");
    }

    // ---------------------------------------------------------------- 反射辅助

    private static Method method(String name) {
        for (Method method : S1LedgerMapper.class.getDeclaredMethods()) {
            if (method.getName().equals(name)) {
                return method;
            }
        }
        throw new IllegalStateException("Mapper 上找不到方法 " + name);
    }

    private static List<String> sqlOf(Method method) {
        List<String> sqls = new ArrayList<>();
        Select select = method.getAnnotation(Select.class);
        if (select != null) {
            sqls.addAll(Arrays.asList(select.value()));
        }
        Insert insert = method.getAnnotation(Insert.class);
        if (insert != null) {
            sqls.addAll(Arrays.asList(insert.value()));
        }
        Update update = method.getAnnotation(Update.class);
        if (update != null) {
            sqls.addAll(Arrays.asList(update.value()));
        }
        return sqls;
    }

    private static Set<String> paramNamesOf(Method method) {
        Set<String> names = new LinkedHashSet<>();
        Annotation[][] annotations = method.getParameterAnnotations();
        for (Annotation[] row : annotations) {
            for (Annotation annotation : row) {
                if (annotation instanceof Param) {
                    names.add(((Param) annotation).value());
                }
            }
        }
        return names;
    }

    /** 保留一个显式"没有被测试覆盖的 SQL 方法"清单，新增方法时提醒补断言。 */
    @Test
    @DisplayName("Mapper 方法清单未擅自扩张")
    void mapperSurfaceIsPinned() {
        Set<String> expected = new HashSet<>(Arrays.asList(
                "selectForUpdate", "insertBalance", "updateByVersion",
                "selectLedgerByBizKey", "insertLedger"));
        Set<String> actual = new LinkedHashSet<>();
        for (Method method : S1LedgerMapper.class.getDeclaredMethods()) {
            if (!method.isSynthetic()) {
                actual.add(method.getName());
            }
        }
        assertEquals(expected, actual, "Mapper 方法集合变了：请同步静态守卫与证据");
    }
}
