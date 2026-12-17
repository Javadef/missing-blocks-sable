#!/bin/bash
# Compiles against the jars the Modrinth app already installed; no Gradle needed.
set -e
cd "$(dirname "$0")"
R="$APPDATA/ModrinthApp"; R="$(cygpath -u "$R")"; L="$R/meta/libraries"; N="$L/net/neoforged"
rm -rf build; mkdir -p build/classes build/lib
unzip -oqj "$R/profiles/Create+/mods/sable-neoforge-1.21.1-2.0.6.jar" 'META-INF/jarjar/*.jar' -d build/lib
unzip -oqj "$R/profiles/Create+/mods/create-1.21.1-6.0.10.jar" 'META-INF/jarjar/ponder-*.jar' -d build/lib
JARS=("$N/neoforge/21.1.268/neoforge-21.1.268-client.jar" "$N/neoforge/21.1.268/neoforge-21.1.268-universal.jar"
  "$L/net/minecraft/client/1.21.1-20240808.144430/client-1.21.1-20240808.144430-srg.jar"
  "$R/profiles/Create+/mods/sable-neoforge-1.21.1-2.0.6.jar" "$R/profiles/Create+/mods/create-1.21.1-6.0.10.jar" build/lib/*.jar
  "$L/net/fabricmc/sponge-mixin/0.15.2+mixin.0.8.7/sponge-mixin-0.15.2+mixin.0.8.7.jar"
  "$L/org/joml/joml/1.10.5/joml-1.10.5.jar" "$L/com/mojang/brigadier/1.3.10/brigadier-1.3.10.jar"
  "$L/it/unimi/dsi/fastutil/8.5.12/fastutil-8.5.12.jar" "$N/bus/8.0.5/bus-8.0.5.jar" "$N/fancymodloader/loader/4.0.45/loader-4.0.45.jar")
while IFS= read -r j; do JARS+=("$j"); done < <(find "$L" -name 'mergetool-2.0.0-api.jar' -o -name 'slf4j-api-2*.jar' -o -name 'logging-1.2*.jar' -o -name 'datafixerupper-8*.jar' -o -name 'netty-buffer-4.1.9*.jar' -o -name 'netty-common-4.1.9*.jar' -o -name 'annotations-24*.jar' -o -name 'guava-32*.jar' -o -name 'lwjgl-opengl-3.3.3.jar' -o -name 'lwjgl-3.3.3.jar' -o -name 'authlib-6*.jar')
CP=""; for j in "${JARS[@]}"; do CP+="$(cygpath -w "$j");"; done
javac --release 21 -proc:none -nowarn -cp "$CP" -d build/classes $(find src -name '*.java')
jar --create --file build/missingblocks-1.10.0.jar -C build/classes . -C resources .
ls -l build/*.jar
