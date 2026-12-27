package com.otel.dynamic.config.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Configuration for instrumenting all classes and methods in a given package.
 *
 * When specified, every public method of every class in the package will be
 * instrumented with span creation. If {@code recursive} is true, sub-packages
 * are also included. If {@code annotations} is specified, only classes annotated
 * with at least one of the listed annotations will be instrumented.
 */
public class PackageConfig {

    @JsonProperty("packageName")
    private String packageName;

    @JsonProperty("recursive")
    private boolean recursive;

    @JsonProperty("annotations")
    private List<String> annotations;

    @JsonProperty("publicOnly")
    private Boolean publicOnly;

    /**
     * Default constructor for JSON deserialization
     */
    public PackageConfig() {
        this.annotations = new ArrayList<>();
    }

    /**
     * Constructor with all fields
     */
    public PackageConfig(String packageName, boolean recursive, List<String> annotations) {
        this.packageName = packageName;
        this.recursive = recursive;
        this.annotations = annotations != null ? annotations : new ArrayList<>();
    }

    /**
     * Copy constructor. Copies the annotations list so the original remains independently mutable.
     */
    public PackageConfig(PackageConfig other) {
        if (other == null) {
            this.annotations = new ArrayList<>();
            return;
        }
        this.packageName = other.packageName;
        this.recursive = other.recursive;
        this.publicOnly = other.publicOnly;
        this.annotations = other.annotations != null
                ? new ArrayList<String>(other.annotations)
                : new ArrayList<String>();
    }

    public String getPackageName() {
        return packageName;
    }

    public void setPackageName(String packageName) {
        this.packageName = packageName;
    }

    public boolean isRecursive() {
        return recursive;
    }

    public void setRecursive(boolean recursive) {
        this.recursive = recursive;
    }

    public List<String> getAnnotations() {
        return annotations;
    }

    public void setAnnotations(List<String> annotations) {
        this.annotations = annotations != null ? annotations : new ArrayList<>();
    }

    public Boolean getPublicOnly() {
        return publicOnly;
    }

    public void setPublicOnly(Boolean publicOnly) {
        this.publicOnly = publicOnly;
    }

    /**
     * Whether only public methods should be instrumented in package mode.
     * Defaults to {@code true} when the JSON property is omitted or null.
     */
    public boolean isPublicOnly() {
        return publicOnly == null || publicOnly;
    }

    @Override
    public String toString() {
        return "PackageConfig{" +
                "packageName='" + packageName + '\'' +
                ", recursive=" + recursive +
                ", annotations=" + annotations +
                ", publicOnly=" + publicOnly +
                '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;

        PackageConfig that = (PackageConfig) o;

        if (recursive != that.recursive) return false;
        if (isPublicOnly() != that.isPublicOnly()) return false;
        if (!Objects.equals(packageName, that.packageName)) return false;
        return annotationsEqual(annotations, that.annotations);
    }

    @Override
    public int hashCode() {
        int result = packageName != null ? packageName.hashCode() : 0;
        result = 31 * result + (recursive ? 1 : 0);
        result = 31 * result + annotationsHashCode(annotations);
        result = 31 * result + (isPublicOnly() ? 1 : 0);
        return result;
    }

    /**
     * Treats {@code null} and an empty list as equivalent.
     */
    static boolean annotationsEqual(List<String> left, List<String> right) {
        boolean leftEmpty = left == null || left.isEmpty();
        boolean rightEmpty = right == null || right.isEmpty();
        if (leftEmpty && rightEmpty) {
            return true;
        }
        if (leftEmpty || rightEmpty) {
            return false;
        }
        return left.equals(right);
    }

    static int annotationsHashCode(List<String> annotations) {
        return (annotations == null || annotations.isEmpty()) ? 0 : annotations.hashCode();
    }
}
