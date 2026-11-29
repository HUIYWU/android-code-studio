package org.jetbrains.kotlin.com.intellij.openapi.util.registry;

import java.util.HashMap;
import java.util.Map;

public final class LiveBytecodeRegistryKeys {
  private LiveBytecodeRegistryKeys() {}

  public static void install() {
    Registry.Companion.mutateContributedKeys(current -> {
      Map<String, RegistryKeyDescriptor> keys = new HashMap<>(current);
      add(keys, "java.annotations.inference.nullable.method", "Infer @Nullable annotation for method results", "false");
      add(keys, "java.annotations.inference.nullable.method.transitivity",
          "If a method result is a call to a @Nullable method, reports the caller as @Nullable as well", "true");
      return keys;
    });
  }

  private static void add(Map<String, RegistryKeyDescriptor> keys, String name, String description, String value) {
    keys.putIfAbsent(name, new RegistryKeyDescriptor(name, description, value, true, false, "com.intellij.java"));
  }
}
