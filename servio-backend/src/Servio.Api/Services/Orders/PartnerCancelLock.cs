using Microsoft.EntityFrameworkCore;
using Servio.Api.Common;
using Servio.Api.Data;

namespace Servio.Api.Services.Orders;

/// <summary>
/// A partner who cancels an order after accepting it (#152) cannot take new work for a while: partner.cancel_lock_minutes
/// (5) after the first such cancel in the last partner.cancel_lock_window_days (7), doubled for each one after (5, 10,
/// 20 … minutes, at most 256× the base). Rejecting a pending order and "customer not there" (#180, the customer owes a fee)
/// do not count. Checked when sending a quote and when accepting an order.
/// </summary>
public static class PartnerCancelLock
{
    private const int MaxDoublings = 8;

    /// <summary>End of the lock for these cancel times (any order), or null when there are none.</summary>
    public static DateTimeOffset? Until(IReadOnlyCollection<DateTimeOffset> cancels, int baseMinutes) =>
        cancels.Count == 0 ? null : cancels.Max().AddMinutes(baseMinutes * (1 << Math.Min(cancels.Count - 1, MaxDoublings)));

    public static async Task EnsureNotLockedAsync(ServioDbContext db, SystemConfigService configs, Guid partnerProfileId,
        DateTimeOffset now, CancellationToken ct)
    {
        var days = await configs.GetIntAsync("partner.cancel_lock_window_days", 7, ct);
        var since = now.AddDays(-days);
        var cancels = await db.OrderAssignments.AsNoTracking()
            .Where(a => a.PartnerProfileId == partnerProfileId && a.CancelledBy == (byte)ActorType.Partner
                        && a.AcceptedAt != null && a.CancellationCharge == null && a.CancelledAt >= since)
            .Select(a => a.CancelledAt!.Value)
            .ToListAsync(ct);
        if (Until(cancels, await configs.GetIntAsync("partner.cancel_lock_minutes", 5, ct)) is { } until && until > now)
        {
            throw new ApiException(StatusCodes.Status422UnprocessableEntity, ErrorCodes.PartnerCancelLocked,
                $"Bạn đã huỷ {cancels.Count} đơn sau khi nhận trong {days} ngày qua, tạm khoá nhận việc đến {OrderWorkflow.LocalTime(until)}");
        }
    }
}
