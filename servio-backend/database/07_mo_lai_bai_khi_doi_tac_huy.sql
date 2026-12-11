/*
  Servio — nâng cấp CSDL đang chạy (12/12/2026): đối tác huỷ đơn thì bài đăng mở lại để khách chọn đối tác khác.
  Một bài đăng có thể có nhiều đơn, nhưng chỉ một đơn chưa huỷ. Thêm tham số khoá đối tác huỷ đơn sau khi nhận.
  CSDL tạo mới bằng 01_schema.sql + 02_seed.sql đã có sẵn, không cần chạy file này.
    sqlcmd -S localhost -E -f 65001 -i 07_mo_lai_bai_khi_doi_tac_huy.sql
  Chạy nhiều lần không sao.
*/
SET QUOTED_IDENTIFIER ON;
SET ANSI_NULLS ON;
GO
USE [Servio];
GO
SET NOCOUNT ON;

IF EXISTS (SELECT 1 FROM sys.key_constraints WHERE name = 'UQ_Orders_ServiceRequestId')
    ALTER TABLE dbo.Orders DROP CONSTRAINT UQ_Orders_ServiceRequestId;
IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = 'UX_Orders_ServiceRequestId_Live')
    CREATE UNIQUE INDEX UX_Orders_ServiceRequestId_Live ON dbo.Orders (ServiceRequestId) WHERE Status <> 9;
GO

INSERT INTO dbo.SystemConfigs ([Key], Value, DataType, [Group], Description)
SELECT c.[Key], c.Value, c.DataType, c.[Group], c.Description
FROM (VALUES
 ('partner.cancel_lock_minutes',     N'5', 'int', 'ORDER', N'Đối tác huỷ đơn sau khi nhận bị khoá nhận việc N phút, nhân đôi mỗi lần huỷ tiếp'),
 ('partner.cancel_lock_window_days', N'7', 'int', 'ORDER', N'Đếm số lần huỷ sau khi nhận trong N ngày gần nhất')
) AS c ([Key], Value, DataType, [Group], Description)
WHERE NOT EXISTS (SELECT 1 FROM dbo.SystemConfigs s WHERE s.[Key] = c.[Key]);
GO
PRINT N'07_mo_lai_bai_khi_doi_tac_huy.sql done';
