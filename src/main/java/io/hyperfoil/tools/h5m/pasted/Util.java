package io.hyperfoil.tools.h5m.pasted;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.Proxy;

import java.util.Set;

public class Util {

    /**
     * Convert a GraalVM polyglot Value to JqValue.
     */
    public static JqValue convertToJqValue(Value value) {
        if (value == null) {
            return null;
        } else if (value.isNull()) {
            if (value.toString().contains("undefined")) {
                return JqString.of(""); //no return is the same as returning a missing key from a ProxyObject?
            } else {
                return null;
            }
        } else if (value.isProxyObject()) {
            Proxy p = value.asProxyObject();
            if (p instanceof ProxyJqArray proxyArr) {
                return proxyArr.getJqArray();
            } else if (p instanceof ProxyJqObject proxyObj) {
                return proxyObj.getJqObject();
            } else {
                return JqString.of(p.toString());
            }
        } else if (value.isBoolean()) {
            return JqBoolean.of(value.asBoolean());
        } else if (value.isNumber()) {
            double v = value.asDouble();
            if (v == Math.rint(v)) {
                return JqNumber.of((long) v);
            } else {
                return JqNumber.of(v);
            }
        } else if (value.isString()) {
            return JqString.of(value.asString());
        } else if (value.hasArrayElements()) {
            return convertToJqArray(value);
        } else if (value.canExecute()) {
            return JqString.of(value.toString());
        } else if (value.hasMembers()) {
            return convertToJqObject(value);
        } else {
            return JqString.of("");
        }
    }

    /**
     * Convert a GraalVM polyglot Value with members to JqObject.
     */
    public static JqObject convertToJqObject(Value value) {
        if (value.isProxyObject() && value.asProxyObject() instanceof ProxyJqObject proxyObj) {
            return proxyObj.getJqObject();
        }
        Set<String> memberKeys = value.getMemberKeys();
        int size = memberKeys.size();
        if (size == 0) {
            return JqObject.EMPTY;
        }
        String[] keys = new String[size];
        JqValue[] values = new JqValue[size];
        int i = 0;
        for (String key : memberKeys) {
            keys[i] = JqValues.internFieldName(key);
            Value element = value.getMember(key);
            if (element == null || element.isNull()) {
                values[i] = JqNull.NULL;
            } else if (element.isProxyObject()) {
                Proxy p = element.asProxyObject();
                if (p instanceof ProxyJqArray proxyArr) {
                    values[i] = proxyArr.getJqArray();
                } else if (p instanceof ProxyJqObject proxyObj) {
                    values[i] = proxyObj.getJqObject();
                } else {
                    values[i] = JqString.of(p.toString());
                }
            } else if (element.isBoolean()) {
                values[i] = JqBoolean.of(element.asBoolean());
            } else if (element.isNumber()) {
                double v = element.asDouble();
                if (v == Math.rint(v)) {
                    values[i] = JqNumber.of(element.asLong());
                } else {
                    values[i] = JqNumber.of(v);
                }
            } else if (element.isString()) {
                values[i] = JqString.of(element.asString());
            } else if (element.hasArrayElements()) {
                values[i] = convertToJqArray(element);
            } else if (element.hasMembers()) {
                values[i] = convertToJqObject(element);
            } else {
                values[i] = JqString.of(element.toString());
            }
            i++;
        }
        return JqObject.ofArrays(keys, values, i);
    }

    /**
     * Convert a GraalVM polyglot Value with array elements to JqArray.
     */
    public static JqArray convertToJqArray(Value value) {
        if (value.isProxyObject() && value.asProxyObject() instanceof ProxyJqArray proxyArr) {
            return proxyArr.getJqArray();
        }
        JqValue[] elements = new JqValue[(int) value.getArraySize()];
        for (int i = 0; i < elements.length; i++) {
            Value element = value.getArrayElement(i);
            if (element == null || element.isNull()) {
                elements[i] = JqNull.NULL;
            } else if (element.isProxyObject()) {
                Proxy p = element.asProxyObject();
                if (p instanceof ProxyJqArray proxyArr) {
                    elements[i] = proxyArr.getJqArray();
                } else if (p instanceof ProxyJqObject proxyObj) {
                    elements[i] = proxyObj.getJqObject();
                } else {
                    elements[i] = JqString.of(p.toString());
                }
            } else if (element.isBoolean()) {
                elements[i] = JqBoolean.of(element.asBoolean());
            } else if (element.isNumber()) {
                double v = element.asDouble();
                if (v == Math.rint(v)) {
                    elements[i] = JqNumber.of(element.asLong());
                } else {
                    elements[i] = JqNumber.of(v);
                }
            } else if (element.isString()) {
                elements[i] = JqString.of(element.asString());
            } else if (element.hasArrayElements()) {
                elements[i] = convertToJqArray(element);
            } else if (element.hasMembers()) {
                elements[i] = convertToJqObject(element);
            } else {
                elements[i] = JqString.of(element.toString());
            }
        }
        return JqArray.ofTrusted(elements);
    }

    /**
     * Convert a JqValue to a Java object suitable for GraalVM proxy getMember/get return.
     * Scalars → Java primitives, objects → ProxyJqObject, arrays → ProxyJqArray.
     */
    public static Object convertFromJq(JqValue value) {
        if (value == null || value.isNull()) {
            return null;
        } else if (value instanceof JqObject obj) {
            return new ProxyJqObject(obj);
        } else if (value instanceof JqArray arr) {
            return new ProxyJqArray(arr);
        } else if (value instanceof JqBoolean bool) {
            return bool.booleanValue();
        } else if (value instanceof JqNumber num) {
            double v = num.doubleValue();
            if (v == Math.rint(v)) {
                return (long) v;
            } else {
                return v;
            }
        } else if (value instanceof JqString str) {
            return str.stringValue();
        } else {
            return value.toJsonString();
        }
    }

}
