public record Location(
        String name,
        double lat,
        double lon,
        String zipCode,
        String timezone,
        String county
) {
    public String displayName() {
        return zipCode == null ? name : name + " (" + zipCode + ")";
    }
}
