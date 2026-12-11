using Microsoft.AspNetCore.Mvc.RazorPages;
using Microsoft.EntityFrameworkCore;
using Servio.Api.Common;
using Servio.Api.Data;

namespace Servio.Api.Pages.Admin;

/// <summary>
/// Right rail "Cần xử lý gấp" of every admin page (loaded by _AdminLayout, refreshed every 30 s): open disputes by SLA,
/// bank-transfer debt payments and cancellation fees waiting for a check, partners waiting for KYC. Newest work first,
/// overdue disputes on top. Key = stable id so the page can tell which items are new and pop a small toast for them.
/// </summary>
public sealed class UrgentModel(ServioDbContext db, TimeProvider clock) : PageModel
{
    public sealed record Item(string Key, string Kind, string Title, string Detail, string Href, DateTimeOffset At, bool Overdue);

    private const int Max = 8;

    public IReadOnlyList<Item> Items { get; private set; } = [];
    public int Total { get; private set; }

    public async Task OnGetAsync(CancellationToken ct)
    {
        var now = clock.GetUtcNow();
        var disputes = await db.Disputes.AsNoTracking()
            .Where(d => d.Status == (byte)DisputeStatus.Open || d.Status == (byte)DisputeStatus.InReview)
            .Select(d => new { d.Id, d.Code, d.Reason, d.SlaDueAt, d.CreatedAt, OrderCode = d.Order.Code })
            .ToListAsync(ct);
        var payments = await db.Transactions.AsNoTracking()
            .Where(t => t.Type == (byte)TransactionType.DebtPayment && t.Provider == (byte)TransactionProvider.BankTransfer
                        && t.Status == (byte)TransactionStatus.Pending)
            .Select(t => new { t.Id, t.Amount, t.CreatedAt, t.User.FullName })
            .ToListAsync(ct);
        var fees = await db.CancellationCharges.AsNoTracking()
            .Where(c => c.Status == (byte)CancellationChargeStatus.Due && c.CollectedTransactionId != null)
            .Select(c => new { c.Id, c.Amount, c.UpdatedAt, OrderCode = c.Order.Code })
            .ToListAsync(ct);
        var kyc = await db.PartnerProfiles.AsNoTracking()
            .Where(p => p.VerificationStatus == (byte)PartnerVerificationStatus.Pending)
            .Select(p => new { p.Id, p.UpdatedAt, p.User.FullName })
            .ToListAsync(ct);

        var items = new List<Item>();
        items.AddRange(disputes.Select(d => new Item("d" + d.Id, "Khiếu nại", $"{d.Code} · {AdminText.Label((DisputeReason)d.Reason)}",
            (d.SlaDueAt < now ? "Quá hạn phản hồi · " : "Hạn ") + AdminText.Time(d.SlaDueAt) + $" · đơn {d.OrderCode}",
            $"/admin/disputes/{d.Id}", d.CreatedAt, d.SlaDueAt < now)));
        items.AddRange(payments.Select(t => new Item("p" + t.Id, "Trả công nợ", $"{t.FullName} · {AdminText.Vnd(t.Amount)}",
            "Khai báo chuyển khoản chờ xác nhận", "/admin/debts", t.CreatedAt, false)));
        items.AddRange(fees.Select(c => new Item("f" + c.Id, "Phí huỷ", $"Đơn {c.OrderCode} · {AdminText.Vnd(c.Amount)}",
            "Khách đã khai báo trả, chờ xác nhận", "/admin/debts", c.UpdatedAt, false)));
        items.AddRange(kyc.Select(p => new Item("k" + p.Id, "Duyệt KYC", p.FullName,
            "Hồ sơ đối tác chờ duyệt", $"/admin/partners/verification/{p.Id}", p.UpdatedAt, false)));

        Total = items.Count;
        Items = items.OrderByDescending(i => i.Overdue).ThenByDescending(i => i.At).Take(Max).ToList();
    }
}
