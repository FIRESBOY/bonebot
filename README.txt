BUILD THE JAR (needs Java 21)
  Option A (local):  install Gradle 9.x, then in this folder run:   gradle build
                     jar appears in build/libs/bonebot-1.0.0.jar
                     (do NOT use the -sources jar)
  Option B (no setup): upload this folder to a new GitHub repo ->
                     Actions tab -> "Build jar" -> download artifact "bonebot-jar".

INSTALL
  Fabric Loader 0.18.1+ and Fabric API for 1.21.11 in your mods folder, plus bonebot-1.0.0.jar.

USE
  K = start/stop, J = dump open GUI slots to chat (tune keywords at top of BoneBot.java).
