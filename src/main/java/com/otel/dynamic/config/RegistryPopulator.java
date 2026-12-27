package com.otel.dynamic.config;

import com.otel.dynamic.agent.DynamicInstrumentationConfig;
import com.otel.dynamic.config.model.AttributeDefinition;
import com.otel.dynamic.config.model.InstrumentationConfig;
import com.otel.dynamic.config.model.MethodConfig;
import com.otel.dynamic.config.model.PackageConfig;
import com.otel.dynamic.config.model.ReturnValueAttribute;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Populates {@link DynamicInstrumentationConfig} from an {@link InstrumentationConfig}
 * without clearing the registry first, then drops keys that disappeared.
 *
 * Also records a metadata checksum covering packages, publicOnly, annotations
 * and concreteOnly so hot-reload can detect matcher-wide changes.
 */
public final class RegistryPopulator {

    private RegistryPopulator() {
    }

    /**
     * Write the current configuration into the cross-classloader registry.
     *
     * @param config configuration snapshot to publish; {@code null} clears method keys
     */
    public static void populate(InstrumentationConfig config) {
        Set<String> newKeys = new HashSet<String>();
        if (config != null && config.getInstrumentations() != null) {
            List<MethodConfig> instrumentations = config.getInstrumentations();
            for (int i = 0; i < instrumentations.size(); i++) {
                MethodConfig mc = instrumentations.get(i);
                if (mc == null || mc.getClassName() == null || mc.getMethodName() == null) {
                    continue;
                }
                String key = mc.getClassName() + "#" + mc.getMethodName();
                newKeys.add(key);

                List<DynamicInstrumentationConfig.AttributeRule> rules =
                        new ArrayList<DynamicInstrumentationConfig.AttributeRule>();
                if (mc.getAttributes() != null) {
                    for (int a = 0; a < mc.getAttributes().size(); a++) {
                        AttributeDefinition attr = mc.getAttributes().get(a);
                        if (attr == null) {
                            continue;
                        }
                        rules.add(new DynamicInstrumentationConfig.AttributeRule(
                                attr.getArgIndex(), attr.getMethodCall(), attr.getAttributeName()));
                    }
                }
                DynamicInstrumentationConfig.register(mc.getClassName(), mc.getMethodName(), rules);

                if (mc.getReturnValueAttributes() != null && !mc.getReturnValueAttributes().isEmpty()) {
                    List<DynamicInstrumentationConfig.ReturnValueRule> returnRules =
                            new ArrayList<DynamicInstrumentationConfig.ReturnValueRule>();
                    for (int r = 0; r < mc.getReturnValueAttributes().size(); r++) {
                        ReturnValueAttribute attr = mc.getReturnValueAttributes().get(r);
                        if (attr == null) {
                            continue;
                        }
                        returnRules.add(new DynamicInstrumentationConfig.ReturnValueRule(
                                attr.getMethodCall(), attr.getAttributeName()));
                    }
                    DynamicInstrumentationConfig.registerReturn(mc.getClassName(), mc.getMethodName(), returnRules);
                } else {
                    // Drop a leftover return property from a previous config and refresh checksum.
                    DynamicInstrumentationConfig.registerReturn(
                            mc.getClassName(), mc.getMethodName(),
                            Collections.<DynamicInstrumentationConfig.ReturnValueRule>emptyList());
                }
            }
        }

        Set<String> oldKeys = new HashSet<String>(DynamicInstrumentationConfig.getAllChecksums().keySet());
        for (String oldKey : oldKeys) {
            if (!newKeys.contains(oldKey)) {
                DynamicInstrumentationConfig.removeEntry(oldKey);
            }
        }

        DynamicInstrumentationConfig.setMetaChecksum(computeMetaChecksum(config));
    }

    /**
     * Deterministic checksum of matcher metadata that is not captured by per-method
     * rule checksums: global/per-method {@code concreteOnly}, packages, {@code publicOnly}
     * and annotations.
     *
     * @param config configuration snapshot, or {@code null}
     * @return MD5 hex digest of the canonical metadata payload
     */
    public static String computeMetaChecksum(InstrumentationConfig config) {
        StringBuilder sb = new StringBuilder();
        Boolean globalConcrete = config != null ? config.getConcreteOnly() : null;
        sb.append("concreteOnly=").append(globalConcrete != null ? globalConcrete : "null").append(';');

        List<String> methodEntries = new ArrayList<String>();
        if (config != null && config.getInstrumentations() != null) {
            List<MethodConfig> methods = config.getInstrumentations();
            for (int i = 0; i < methods.size(); i++) {
                MethodConfig mc = methods.get(i);
                if (mc == null) {
                    continue;
                }
                methodEntries.add((mc.getClassName() != null ? mc.getClassName() : "")
                        + "#"
                        + (mc.getMethodName() != null ? mc.getMethodName() : "")
                        + ":"
                        + (mc.getConcreteOnly() != null ? mc.getConcreteOnly() : "null"));
            }
        }
        Collections.sort(methodEntries);
        sb.append("methods=");
        for (int i = 0; i < methodEntries.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(methodEntries.get(i));
        }
        sb.append(';');

        List<String> packageEntries = new ArrayList<String>();
        if (config != null && config.getPackages() != null) {
            List<PackageConfig> packages = config.getPackages();
            for (int i = 0; i < packages.size(); i++) {
                PackageConfig pkg = packages.get(i);
                if (pkg == null) {
                    continue;
                }
                List<String> annotations = new ArrayList<String>();
                if (pkg.getAnnotations() != null) {
                    for (int a = 0; a < pkg.getAnnotations().size(); a++) {
                        String annotation = pkg.getAnnotations().get(a);
                        annotations.add(annotation != null ? annotation : "");
                    }
                }
                Collections.sort(annotations);
                StringBuilder pkgSb = new StringBuilder();
                pkgSb.append(pkg.getPackageName() != null ? pkg.getPackageName() : "")
                     .append('|')
                     .append(pkg.isRecursive())
                     .append('|')
                     .append(pkg.isPublicOnly())
                     .append('|');
                for (int a = 0; a < annotations.size(); a++) {
                    if (a > 0) {
                        pkgSb.append(',');
                    }
                    pkgSb.append(annotations.get(a));
                }
                packageEntries.add(pkgSb.toString());
            }
        }
        Collections.sort(packageEntries);
        sb.append("packages=");
        for (int i = 0; i < packageEntries.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(packageEntries.get(i));
        }

        return md5(sb.toString());
    }

    private static String md5(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
