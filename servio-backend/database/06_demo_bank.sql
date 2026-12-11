/*
  Servio — điền tài khoản nhận tiền MINH HOẠ cho bản demo (11/12/2026): app đối tác hiện ở "Khai báo trả nợ",
  app khách hiện khi trả phí huỷ. Chỉ điền vào ô còn trống, không ghi đè số đã nhập ở AW-15.
    sqlcmd -S localhost -E -f 65001 -i 06_demo_bank.sql
  Đây không phải tài khoản thật: khi vận hành thật, sửa ở trang quản trị AW-15 (Cấu hình hệ thống).
*/
SET QUOTED_IDENTIFIER ON;
SET ANSI_NULLS ON;
GO
USE [Servio];
GO
SET NOCOUNT ON;

UPDATE s SET Value = d.Value
FROM dbo.SystemConfigs s
JOIN (VALUES
 ('payment.bank_name',           N'Vietcombank (demo)'),
 ('payment.bank_account_number', N'9999 0000 1234'),
 ('payment.bank_account_holder', N'CONG TY SERVIO (DEMO)')
) AS d ([Key], Value) ON d.[Key] = s.[Key]
WHERE s.Value = N'';
GO
PRINT N'06_demo_bank.sql done';
