IF NOT EXISTS (SELECT 1 FROM SeverityLevels WHERE severity_id = 0)
    INSERT INTO SeverityLevels (severity_id, severity_name, severity_color)
    VALUES (0, N'Примечание', '#BDBDBD')
GO

IF NOT EXISTS (SELECT 1 FROM SeverityLevels WHERE severity_id = 1)
    INSERT INTO SeverityLevels (severity_id, severity_name, severity_color)
    VALUES (1, N'Информация', '#2196F3')
GO

IF NOT EXISTS (SELECT 1 FROM SeverityLevels WHERE severity_id = 2)
    INSERT INTO SeverityLevels (severity_id, severity_name, severity_color)
    VALUES (2, N'Предупреждение', '#FFC107')
GO

IF NOT EXISTS (SELECT 1 FROM SeverityLevels WHERE severity_id = 3)
    INSERT INTO SeverityLevels (severity_id, severity_name, severity_color)
    VALUES (3, N'Ошибка', '#F44336')
GO

-- Без префикса N в базах с некириллической сортировкой названия сохранялись как '????'
UPDATE SeverityLevels
SET severity_name = CASE severity_id
                        WHEN 0 THEN N'Примечание'
                        WHEN 1 THEN N'Информация'
                        WHEN 2 THEN N'Предупреждение'
                        WHEN 3 THEN N'Ошибка'
    END
WHERE severity_id BETWEEN 0 AND 3
  AND severity_name LIKE '%?%'
GO

INSERT INTO Settings (setting_key, setting_value)
SELECT 'cleanup_enabled', 'false'
    WHERE NOT EXISTS (SELECT 1 FROM Settings WHERE setting_key = 'cleanup_enabled')
GO

INSERT INTO Settings (setting_key, setting_value)
SELECT 'cleanup_excluded_event_ids', ''
    WHERE NOT EXISTS (SELECT 1 FROM Settings WHERE setting_key = 'cleanup_excluded_event_ids')
GO

INSERT INTO Settings (setting_key, setting_value)
SELECT 'cleanup_days', '365'
    WHERE NOT EXISTS (SELECT 1 FROM Settings WHERE setting_key = 'cleanup_days')
GO