IF
OBJECT_ID('SeverityLevels', 'U') IS NULL
CREATE TABLE SeverityLevels
(
    severity_id    INT PRIMARY KEY,
    severity_name  NVARCHAR(50) NOT NULL,
    severity_color VARCHAR(20)
) GO

IF
OBJECT_ID('Users', 'U') IS NULL
CREATE TABLE Users
(
    user_id   INT PRIMARY KEY,
    user_name NVARCHAR(1000) NOT NULL,
    uuid      VARCHAR(36) NOT NULL
) GO

IF
OBJECT_ID('Computers', 'U') IS NULL
CREATE TABLE Computers
(
    computer_id   INT PRIMARY KEY,
    computer_name NVARCHAR(1000) NOT NULL
) GO

IF
OBJECT_ID('Applications', 'U') IS NULL
CREATE TABLE Applications
(
    app_id   INT PRIMARY KEY,
    app_name NVARCHAR(1000) NOT NULL
) GO

IF
OBJECT_ID('Metadata', 'U') IS NULL
CREATE TABLE Metadata
(
    metadata_id   INT PRIMARY KEY,
    metadata_name NVARCHAR(1000) NOT NULL,
    uuid          VARCHAR(36) NOT NULL
) GO

IF
OBJECT_ID('EventNames', 'U') IS NULL
CREATE TABLE EventNames
(
    event_id         INT PRIMARY KEY,
    event_code       NVARCHAR(1000) NOT NULL,
    event_human_name NVARCHAR(1000)
) GO

-- Базы, созданные прежними версиями: ключ справочника - код из журнала, а uuid и имена в журнале
-- повторяться могут, поэтому ограничения уникальности на них снимаются
DECLARE @sql NVARCHAR(MAX) = N''
SELECT @sql = @sql + N'ALTER TABLE ' + QUOTENAME(OBJECT_NAME(parent_object_id))
                   + N' DROP CONSTRAINT ' + QUOTENAME(name) + N' '
FROM sys.key_constraints
WHERE type = 'UQ'
  AND parent_object_id IN (OBJECT_ID('Users'), OBJECT_ID('Computers'), OBJECT_ID('Applications'),
                           OBJECT_ID('Metadata'), OBJECT_ID('EventNames'))
EXEC (@sql)
GO

IF EXISTS (SELECT 1 FROM sys.columns
           WHERE object_id = OBJECT_ID('Users') AND name = 'user_name' AND max_length < 2000)
    ALTER TABLE Users ALTER COLUMN user_name NVARCHAR(1000) NOT NULL
GO

IF EXISTS (SELECT 1 FROM sys.columns
           WHERE object_id = OBJECT_ID('Computers') AND name = 'computer_name' AND max_length < 2000)
    ALTER TABLE Computers ALTER COLUMN computer_name NVARCHAR(1000) NOT NULL
GO

IF EXISTS (SELECT 1 FROM sys.columns
           WHERE object_id = OBJECT_ID('Applications') AND name = 'app_name' AND max_length < 2000)
    ALTER TABLE Applications ALTER COLUMN app_name NVARCHAR(1000) NOT NULL
GO

IF EXISTS (SELECT 1 FROM sys.columns
           WHERE object_id = OBJECT_ID('Metadata') AND name = 'metadata_name' AND max_length < 2000)
    ALTER TABLE Metadata ALTER COLUMN metadata_name NVARCHAR(1000) NOT NULL
GO

IF EXISTS (SELECT 1 FROM sys.columns
           WHERE object_id = OBJECT_ID('EventNames') AND name = 'event_code' AND max_length < 2000)
    ALTER TABLE EventNames ALTER COLUMN event_code NVARCHAR(1000) NOT NULL
GO

IF EXISTS (SELECT 1 FROM sys.columns
           WHERE object_id = OBJECT_ID('EventNames') AND name = 'event_human_name' AND max_length < 2000)
    ALTER TABLE EventNames ALTER COLUMN event_human_name NVARCHAR(1000)
GO

-- Точка продолжения переноса, всегда одна строка (см. SyncState.java)
IF OBJECT_ID('SyncState', 'U') IS NULL
CREATE TABLE SyncState
(
    id                 INT PRIMARY KEY CHECK (id = 1),
    last_source_row_id BIGINT NOT NULL,
    row_id_offset      BIGINT NOT NULL,
    last_row_ticks     BIGINT,
    max_ticks          BIGINT,
    generation         INT    NOT NULL,
    source_path        NVARCHAR(1000)
)
GO

IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('SyncState') AND name = 'source_path')
    ALTER TABLE SyncState ADD source_path NVARCHAR(1000)
GO

-- Точка продолжения для текстового журнала, всегда одна строка (см. TextPosition.java)
IF OBJECT_ID('TextJournalState', 'U') IS NULL
CREATE TABLE TextJournalState
(
    id          INT PRIMARY KEY CHECK (id = 1),
    journal_id  NVARCHAR(100) NOT NULL,
    file_name   NVARCHAR(100) NOT NULL,
    file_offset BIGINT        NOT NULL,
    last_start  BIGINT        NOT NULL,
    last_hash   VARCHAR(64),
    last_date   DATETIME2(3),
    at_end      BIT           NOT NULL,
    resync_date DATETIME2(3)
)
GO

-- Поколение кодов журнала для следующих записей (см. CodeRestarts.java)
IF COL_LENGTH('TextJournalState', 'code_generation') IS NULL
    ALTER TABLE TextJournalState ADD code_generation INT
GO

-- NULL - позицию сохранила версия без таблицы JournalFiles (см. JournalFiles.java)
IF COL_LENGTH('TextJournalState', 'files_known') IS NULL
    ALTER TABLE TextJournalState ADD files_known BIT
GO

-- Файлы .lgp текстового журнала: какие прочитаны от начала до конца и какие удалены (см. JournalFiles.java)
IF OBJECT_ID('JournalFiles', 'U') IS NULL
CREATE TABLE JournalFiles
(
    file_name      NVARCHAR(100) PRIMARY KEY,
    journal_id     NVARCHAR(100) NOT NULL,
    read_size      BIGINT,
    delete_started DATETIME2(0),
    deleted_at     DATETIME2(0),
    index_left     BIT NOT NULL DEFAULT 0,
    first_date     DATETIME2(0),
    last_date      DATETIME2(0)
)
GO

-- Перенесенные строки журнала, которые еще предстоит удалить из файла SQLite (номера rowID журнала)
IF OBJECT_ID('PendingSourceDelete', 'U') IS NULL
CREATE TABLE PendingSourceDelete
(
    first_id BIGINT PRIMARY KEY,
    last_id  BIGINT NOT NULL
)
GO

-- Коды событий, которые не перенесены по настройке skipped_events: такие строки остаются в журнале
IF COL_LENGTH('PendingSourceDelete', 'kept_event_codes') IS NULL
    ALTER TABLE PendingSourceDelete ADD kept_event_codes NVARCHAR(MAX)
GO

-- Когда последний раз пропущено событие по настройке skipped_events (см. EventFilter.java)
IF OBJECT_ID('SkippedEvents', 'U') IS NULL
CREATE TABLE SkippedEvents
(
    event_code NVARCHAR(1000) NOT NULL,
    last_date  DATETIME2(3)   NOT NULL
)
GO

IF OBJECT_ID('Settings', 'U') IS NULL
CREATE TABLE Settings
(
    setting_key   NVARCHAR(100) PRIMARY KEY,
    setting_value NVARCHAR(MAX)
) GO

IF
OBJECT_ID('EventLogSync', 'U') IS NULL
CREATE TABLE EventLogSync
(
    row_id           BIGINT,
    event_date       DATETIME2(3) NOT NULL,
    transaction_date DATETIME2(3) NOT NULL,
    transaction_id   INT,
    session_id       INT,
    user_id          INT,
    event_id         INT,
    computer_id      INT,
    app_id           INT,
    metadata_id      INT,
    severity         INT,
    comment          NVARCHAR(MAX),
    data_info        NVARCHAR(MAX),
    data             NVARCHAR(MAX),
    search_content   NVARCHAR(MAX),
    CONSTRAINT PK_EventLogSync PRIMARY KEY CLUSTERED (row_id),

    CONSTRAINT FK_EventLog_User FOREIGN KEY (user_id) REFERENCES Users (user_id),
    CONSTRAINT FK_EventLog_Event FOREIGN KEY (event_id) REFERENCES EventNames (event_id),
    CONSTRAINT FK_EventLog_Computer FOREIGN KEY (computer_id) REFERENCES Computers (computer_id),
    CONSTRAINT FK_EventLog_App FOREIGN KEY (app_id) REFERENCES Applications (app_id),
    CONSTRAINT FK_EventLog_Metadata FOREIGN KEY (metadata_id) REFERENCES Metadata (metadata_id),
    CONSTRAINT FK_EventLog_Severity FOREIGN KEY (severity) REFERENCES SeverityLevels (severity_id)
) WITH (DATA_COMPRESSION = PAGE)
    GO

-- Базы, созданные прежними версиями: длинные записи журнала не помещались в эти колонки
IF EXISTS (SELECT 1 FROM sys.columns
           WHERE object_id = OBJECT_ID('EventLogSync') AND name = 'comment' AND max_length <> -1)
    ALTER TABLE EventLogSync ALTER COLUMN comment NVARCHAR(MAX)
GO

IF EXISTS (SELECT 1 FROM sys.columns
           WHERE object_id = OBJECT_ID('EventLogSync') AND name = 'data_info' AND max_length <> -1)
    ALTER TABLE EventLogSync ALTER COLUMN data_info NVARCHAR(MAX)
GO

IF EXISTS (SELECT 1 FROM sys.columns
           WHERE object_id = OBJECT_ID('EventLogSync') AND name = 'data' AND max_length <> -1)
    ALTER TABLE EventLogSync ALTER COLUMN data NVARCHAR(MAX)
GO

    IF NOT EXISTS
(
    SELECT
    *
    FROM
    sys
    .
    columns
    WHERE
    object_id =
    OBJECT_ID
(
    'EventLogSync'
)
    AND name = 'event_hour')
BEGIN
ALTER TABLE EventLogSync
    ADD event_hour AS DATEPART(HOUR, event_date) PERSISTED;
END
GO

IF NOT EXISTS (SELECT * FROM sys.columns
                   WHERE object_id = OBJECT_ID('EventLogSync')
                   AND name = 'event_dw')
BEGIN
ALTER TABLE EventLogSync
    ADD event_dw AS (DATEDIFF(day, 0, event_date) % 7) + 1 PERSISTED;
END
GO

-- Поиск по GUID: data целиком не индексируется. Колонка вычисляемая, место занимает только индекс
IF NOT EXISTS (SELECT * FROM sys.columns
               WHERE object_id = OBJECT_ID('EventLogSync')
               AND name = 'data_key')
    ALTER TABLE EventLogSync
        ADD data_key AS CASE WHEN LEN(data) = 36 THEN CAST(data AS NVARCHAR(36)) END
GO

IF NOT EXISTS (SELECT * FROM sys.indexes
               WHERE name = 'IX_EventLogSync_DataKey_Date'
               AND object_id = OBJECT_ID('EventLogSync'))
    CREATE INDEX IX_EventLogSync_DataKey_Date
        ON EventLogSync (data_key, event_date) WITH (DATA_COMPRESSION = PAGE)
GO

IF OBJECT_ID('ViewEventLog', 'V') IS NOT NULL
DROP VIEW ViewEventLog
    GO

CREATE VIEW ViewEventLog AS
SELECT l.row_id,
       l.event_date,
       l.event_hour,
       l.event_dw,
       l.transaction_date,
       l.transaction_id,
       l.session_id,
       u.user_name,
       u.uuid     AS user_uuid,
       en.event_human_name,
       en.event_code,
       c.computer_name,
       a.app_name,
       m.metadata_name,
       m.uuid     AS metadata_uuid,
       sl.severity_name,
       sl.severity_color,
       l.comment,
       l.data_info,
       l.data,
       l.search_content,
       l.user_id,
       l.event_id,
       l.computer_id,
       l.app_id,
       l.metadata_id,
       l.severity AS severity_id
FROM EventLogSync l
         LEFT JOIN Users u ON l.user_id = u.user_id
         LEFT JOIN EventNames en ON l.event_id = en.event_id
         LEFT JOIN Computers c ON l.computer_id = c.computer_id
         LEFT JOIN Applications a ON l.app_id = a.app_id
         LEFT JOIN Metadata m ON l.metadata_id = m.metadata_id
         LEFT JOIN SeverityLevels sl ON l.severity = sl.severity_id GO

IF NOT EXISTS (SELECT * FROM sys.indexes 
               WHERE name = 'IX_EventLogSync_EventDate' 
               AND object_id = OBJECT_ID('EventLogSync'))
BEGIN
CREATE INDEX IX_EventLogSync_EventDate
    ON EventLogSync (event_date DESC) INCLUDE (user_id, event_id, severity, computer_id, app_id, metadata_id)
        WITH (DATA_COMPRESSION = PAGE);
END
GO

IF NOT EXISTS (SELECT * FROM sys.indexes 
               WHERE name = 'IX_EventLogSync_EventId_Date_Session' 
               AND object_id = OBJECT_ID('EventLogSync'))
BEGIN
CREATE INDEX IX_EventLogSync_EventId_Date_Session
    ON EventLogSync (event_id, event_date) INCLUDE (session_id, metadata_id)
        WITH (DATA_COMPRESSION = PAGE);
END
GO

IF NOT EXISTS (SELECT * FROM sys.indexes
               WHERE name = 'IX_EventLogSync_EventId_Date_Session'
               AND object_id = OBJECT_ID('EventLogSync'))
BEGIN
CREATE INDEX IX_EventLogSync_EventId_Date_Session
    ON EventLogSync (event_id, event_date) INCLUDE (session_id, metadata_id)
        WITH (DATA_COMPRESSION = PAGE);
END
GO

IF NOT EXISTS (SELECT * FROM sys.indexes 
               WHERE name = 'IX_EventLogSync_Date_Severity' 
               AND object_id = OBJECT_ID('EventLogSync'))
BEGIN
CREATE INDEX IX_EventLogSync_Date_Severity
    ON EventLogSync (event_date, severity) INCLUDE (user_id, event_id)
        WITH (DATA_COMPRESSION = PAGE);
END
GO

IF NOT EXISTS (SELECT * FROM sys.indexes
               WHERE name = 'IX_EventLogSync_Date_Only'
               AND object_id = OBJECT_ID('EventLogSync'))
BEGIN
CREATE INDEX IX_EventLogSync_Date_Only
    ON EventLogSync (event_date) WITH (DATA_COMPRESSION = PAGE);
END
GO

    IF NOT EXISTS (SELECT * FROM sys.indexes 
                   WHERE name = 'IX_EventLogSync_Date_Hour' 
                   AND object_id = OBJECT_ID('EventLogSync'))
BEGIN
CREATE INDEX IX_EventLogSync_Date_Hour
    ON EventLogSync (event_date, event_hour) WITH (DATA_COMPRESSION = PAGE);
END
GO

IF NOT EXISTS (SELECT * FROM sys.indexes
                   WHERE name = 'IX_EventLogSync_Date_Hour_DW'
                   AND object_id = OBJECT_ID('EventLogSync'))
BEGIN
CREATE INDEX IX_EventLogSync_Date_Hour_DW
    ON EventLogSync (event_date, event_hour, event_dw)
    WITH (DATA_COMPRESSION = PAGE);
END
GO