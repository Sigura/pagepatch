# Enum.valueOf finds an enum's constants through its public values() by reflection (Workspaces reads Mode back
# this way); ProGuard would otherwise make values() private, and valueOf then fails with "is not an enum class".
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
