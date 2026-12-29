package ua.haponov.dto.reports;


public record BackgroundTaskDto(
        String name,
        String status,
        String start,
        String end,
        Long duration
) {
}
