package ua.haponov.dto;

import lombok.Data;
import java.time.LocalDateTime;

@Data
public class Log {

    private Long id;
    private LocalDateTime timestamp;
    private String severityName;
    private String severityColor;
    private String message;
    private String metadataName;
    private String applicationName;
    private String computerName;
    private String eventName;
    private String userName;
    private String dataInfo;
    /** GUID ссылки на объект 1С или null. Другое содержимое data сюда не попадает. */
    private String data;
    private String eventCode;
    private Integer severityId;
    private Integer session;
    private Integer transactionId;

}