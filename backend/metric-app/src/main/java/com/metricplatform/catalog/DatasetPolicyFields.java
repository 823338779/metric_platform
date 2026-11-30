package com.metricplatform.catalog;

import com.metricplatform.catalog.BuildContracts.ErrorView;
import java.math.BigInteger;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** 只向固定构建索取经封存的物理列清单，合法行值用精确整数或字符表示。 */
final class DatasetPolicyFields {
    static final String UNRESOLVED = "DATASET_POLICY_UNRESOLVED";
    private static final String CHARACTER_PATTERN = "(?:CHAR|VARCHAR)(?:\\([1-9][0-9]*\\))?|STRING";
    private static final Pattern CHARACTER = Pattern.compile(CHARACTER_PATTERN);
    private static final String INTEGER_TEXT = "[+-]?[0-9]+";
    private static final Pattern SIGNED = Pattern.compile(INTEGER_TEXT);
    private static final Map<String, Integer> BITS =
            Map.of(
                    "TINYINT",
                    8,
                    "SMALLINT",
                    16,
                    "INT",
                    32,
                    "INTEGER",
                    32,
                    "BIGINT",
                    64,
                    "LARGEINT",
                    128);

    private DatasetPolicyFields() {}

    static Map<String, String> read(BuildGateway gateway, UUID build, String node) {
        var view = gateway.resource(build, node);
        if (view == null
                || !build.equals(view.buildId())
                || !node.equals(view.resourceId())
                || view.policyColumns() == null
                || view.policyColumns().isEmpty()) throw unresolved(build);
        return view.policyColumns();
    }

    static BuildGateway.Failure unresolved(UUID build) {
        return new BuildGateway.Failure(
                422, new ErrorView(UNRESOLVED, "无法用指定构建的字段和账号属性验证数据集权限", false, null, build));
    }

    static String type(Map<String, String> fields, String name, UUID build) {
        String type = fields.get(name);
        if (type == null || type.isBlank()) throw unresolved(build);
        return type.trim().toUpperCase(Locale.ROOT);
    }

    static boolean rowType(String type) {
        return CHARACTER.matcher(type).matches() || BITS.containsKey(type);
    }

    static List<Object> convert(String type, List<String> values, UUID build) {
        if (CHARACTER.matcher(type).matches()) return List.copyOf(values);
        var bits = BITS.get(type);
        if (bits == null) throw unresolved(build);
        // bitLength 使用补码符号位，覆盖每种有符号整数的上下界。
        return values.stream()
                .map(
                        value -> {
                            if (!SIGNED.matcher(value).matches()) throw unresolved(build);
                            var number = new BigInteger(value);
                            if (number.bitLength() >= bits) throw unresolved(build);
                            return (Object) number;
                        })
                .distinct()
                .toList();
    }
}
