# WebShelf release shrinking rules.
# Compose, Room and AndroidX WebKit ship their own consumer rules, so this
# file only adds defensive keeps for the Room-generated code and entities.
-keep class dev.webshelf.app.**_Impl { *; }
-keep @androidx.room.Database class * { *; }
-keep @androidx.room.Entity class * { *; }
