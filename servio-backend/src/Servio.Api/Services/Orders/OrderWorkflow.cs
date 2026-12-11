using System.Globalization;
using Microsoft.EntityFrameworkCore;
using Servio.Api.Common;
using Servio.Api.Data;
using Servio.Api.Data.Entities;
using Servio.Api.Hubs;
using Servio.Api.Services.Chat;
using Servio.Api.Services.Feed;
using Servio.Api.Services.Notifications;

namespace Servio.Api.Services.Orders;

/// <summary>
/// Shared steps of every order transition (F-ORD-02): move the assignment, stamp its times, write OrderStatusHistory,
/// re-aggregate the order (2.5.1) and, after the caller saved, push OrderStatusChanged plus a system chat message.
/// </summary>
public sealed class OrderWorkflow(
    ServioDbContext db,
    ChatService chat,
    FeedService feed,
    IRealtimeNotifier notifier,
    NotificationService notifications,
    SystemConfigService configs,
    TimeProvider clock,
    ILogger<OrderWorkflow> logger)
{
    /// <summary>Tracked order with everything a transition needs: assignments, their partners and the customer.</summary>
    public Task<Order?> FindAsync(Guid orderId, CancellationToken ct) =>
        db.Orders
            .Include(o => o.Customer)
            .Include(o => o.OrderAssignments).ThenInclude(a => a.PartnerProfile)
            .FirstOrDefaultAsync(o => o.Id == orderId, ct);

    /// <summary>The partner's own assignment of the order (404 otherwise). Disputed orders are frozen (0.2.7 ý 10).</summary>
    public async Task<(Order Order, OrderAssignment Assignment)> FindPartnerPartAsync(
        Guid partnerUserId, Guid orderId, Guid assignmentId, CancellationToken ct)
    {
        var order = await FindAsync(orderId, ct);
        var assignment = order?.OrderAssignments.FirstOrDefault(a => a.Id == assignmentId && a.PartnerProfile.UserId == partnerUserId);
        if (order is null || assignment is null)
        {
            throw ApiException.NotFound("Không tìm thấy đơn");
        }
        EnsureNotDisputed(order);
        return (order, assignment);
    }

    public static void EnsureNotDisputed(Order order)
    {
        if (order.Status == (byte)OrderStatus.Disputed)
        {
            throw new ApiException(StatusCodes.Status409Conflict, ErrorCodes.OrderDisputed, "Đơn đang được xử lý khiếu nại, tạm dừng thao tác");
        }
    }

    /// <summary>
    /// Applies one assignment transition to tracked entities; the caller saves. History: one row for the assignment,
    /// plus an order-level row only when the order lands on a different status than the assignment.
    /// </summary>
    public async Task<OrderStatusChangedDto> MoveAsync(Order order, OrderAssignment assignment, OrderStatus to,
        ActorType by, Guid? userId, string? note, CancellationToken ct)
    {
        var from = (OrderStatus)assignment.Status;
        OrderStateMachine.EnsureCanMove(from, to);
        var now = clock.GetUtcNow();
        StampAssignment(assignment, to, by, note, now);
        if (from == OrderStatus.OnTheWay)
        {
            // Tracking ends here (0.2.7 ý 5): drop the live position, keep only the check-in point (data minimisation).
            assignment.LastLatitude = assignment.LastLongitude = null;
            assignment.LastLocationAccuracy = null;
            assignment.LastLocationAt = null;
        }
        AddHistory(order, assignment, from, to, by, userId, note, now);

        var before = (OrderStatus)order.Status;
        var after = OrderStateMachine.Aggregate(order.OrderAssignments.Select(a => (OrderStatus)a.Status), hasOpenDispute: false);
        if (after != before)
        {
            order.Status = (byte)after;
            await StampOrderAsync(order, after, by, note, now, ct);
            if (after != to)
            {
                AddHistory(order, null, before, after, by, userId, note, now);
            }
        }
        order.UpdatedAt = now;
        return new OrderStatusChangedDto(order.Id, assignment.Id, after, to, now, by);
    }

    /// <summary>
    /// Order-level move that does not come from an assignment (dispute opened or closed): writes one history row with
    /// assignmentId null. The returned change carries <paramref name="assignment"/> so the apps can refresh it.
    /// </summary>
    public OrderStatusChangedDto SetOrderStatus(Order order, OrderAssignment assignment, OrderStatus to, ActorType by,
        Guid? userId, Guid? adminId, string? note)
    {
        var now = clock.GetUtcNow();
        var from = (OrderStatus)order.Status;
        AddHistory(order, null, from, to, by, userId, note, now);
        order.OrderStatusHistories.Last().ChangedByAdminId = adminId;
        order.Status = (byte)to;
        order.UpdatedAt = now;
        return new OrderStatusChangedDto(order.Id, assignment.Id, to, (OrderStatus)assignment.Status, now, by);
    }

    /// <summary>
    /// Recomputes money from the live assignments (2.6.1): each assignment from its snapshot rate, the order as the sum.
    /// Called when the order is created and when an extra charge is approved.
    /// </summary>
    public static void Reprice(Order order)
    {
        var live = order.OrderAssignments.Where(a => a.Status != (byte)OrderStatus.Cancelled).ToList();
        foreach (var a in live)
        {
            var price = OrderStateMachine.Price((long)a.Amount, (long)a.ExtraChargeTotal, a.CommissionRateSnapshot);
            a.CommissionAmount = price.Commission;
            a.Earning = price.Earning;
            a.CustomerPayable = price.Gross;
        }
        order.SubTotal = live.Sum(a => a.Amount);
        order.ExtraChargeTotal = live.Sum(a => a.ExtraChargeTotal);
        order.TotalAmount = live.Sum(a => a.CustomerPayable);
        order.CommissionAmount = live.Sum(a => a.CommissionAmount);
        order.PartnerEarning = live.Sum(a => a.Earning);
    }

    /// <summary>
    /// After commit: an optional system line in their chat, an inbox + push notification (ORDER_STATUS_CHANGED) to the
    /// side that did not make the change (both when SYSTEM/ADMIN did), then OrderStatusChanged to both sides. The hub event
    /// goes last so an app reloading on it already finds the chat line and the notification.
    /// </summary>
    public async Task PublishAsync(Order order, OrderAssignment assignment, OrderStatusChangedDto change, string? systemMessage, CancellationToken ct)
    {
        (AppFlavor, Guid) customer = (AppFlavor.Customer, order.Customer.UserId);
        (AppFlavor, Guid) partner = (AppFlavor.Partner, assignment.PartnerProfile.UserId);
        if (systemMessage is not null)
        {
            await SystemMessageAsync(order.ServiceRequestId, assignment.PartnerProfileId, systemMessage, ct);
        }
        IReadOnlyList<(AppFlavor, Guid)> to = change.ChangedBy switch
        {
            ActorType.Customer => [partner],
            ActorType.Partner => [customer],
            _ => [customer, partner],
        };
        await NotifyOrderAsync(order, to, systemMessage ?? "Trạng thái đơn đã thay đổi.", ct);
        await notifier.OrderEventAsync([customer, partner], RealtimeEvents.OrderStatusChanged, change, ct);
    }

    /// <summary>Inbox + push about an order: title "Đơn OD…", opens the order screen (deepLink orders/{id}).</summary>
    public Task NotifyOrderAsync(Order order, IReadOnlyList<(AppFlavor Flavor, Guid UserId)> to, string body, CancellationToken ct,
        NotificationType type = NotificationType.OrderStatusChanged) =>
        notifications.SendAsync(to, type, $"Đơn {order.Code}", body, new { orderId = order.Id }, $"orders/{order.Id}", ct);

    /// <summary>The order change is already saved, so a failed chat line is only logged (spec 0.2.7 ý 12).</summary>
    public async Task SystemMessageAsync(Guid serviceRequestId, Guid partnerProfileId, string text, CancellationToken ct)
    {
        try
        {
            await chat.AddSystemMessageAsync(serviceRequestId, partnerProfileId, text, ct);
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            logger.LogWarning(e, "System message for request {RequestId} failed", serviceRequestId);
        }
    }

    /// <summary>
    /// The partner backed out (#66 reject, #152 cancel after accepting, acceptance timeout): the order is dead but the job
    /// is not, so the post goes back to OPEN and the customer picks another quote (a new order; only one live order per
    /// post). The quotes this match rejected come back with their chats. The partner's own quote is withdrawn, so they
    /// cannot quote this post again (one quote per partner and revision) and the feed hides it from them. A SCHEDULED post
    /// gets its quoting time back; a NOW post past its 2-hour window is left to the expiry job. Caller saves.
    /// </summary>
    public async Task<bool> ReopenRequestAsync(Order order, CancellationToken ct)
    {
        var request = await db.ServiceRequests.FirstAsync(r => r.Id == order.ServiceRequestId, ct);
        if (order.Status != (byte)OrderStatus.Cancelled || request.Status != (byte)ServiceRequestStatus.Matched)
        {
            return false;
        }
        var now = clock.GetUtcNow();
        var gone = order.OrderAssignments.Select(a => a.PartnerProfileId).ToHashSet();
        var quotes = await db.Quotes.Where(q => q.ServiceRequestId == request.Id && q.RequestRevision == request.Revision
                                                && (q.Status == (byte)QuoteStatus.Accepted || q.Status == (byte)QuoteStatus.Rejected))
            .ToListAsync(ct);
        foreach (var q in quotes)
        {
            q.Status = (byte)(gone.Contains(q.PartnerProfileId) ? QuoteStatus.Withdrawn : QuoteStatus.Pending);
            q.RespondedAt = gone.Contains(q.PartnerProfileId) ? now : null;
            q.UpdatedAt = now;
        }
        var back = quotes.Where(q => q.Status == (byte)QuoteStatus.Pending).Select(q => q.PartnerProfileId).ToHashSet();
        var chats = await db.Conversations.Where(c => c.ServiceRequestId == request.Id && c.OrderId == null
                                                      && c.Status == (byte)ConversationStatus.ReadOnly).ToListAsync(ct);
        foreach (var c in chats.Where(c => back.Contains(c.PartnerProfileId)))
        {
            c.Status = (byte)ConversationStatus.Active;
            c.UpdatedAt = now;
        }
        if (request.ScheduleType == (byte)ScheduleType.Scheduled && request.ScheduledStartAt is { } start)
        {
            var hours = await configs.GetIntAsync("post.expire_hours", 24, ct);
            var again = now.AddHours(hours) < start ? now.AddHours(hours) : start;
            request.ExpiresAt = again > request.ExpiresAt ? again : request.ExpiresAt;
        }
        request.Status = (byte)ServiceRequestStatus.Open;
        request.UpdatedAt = now;
        return true;
    }

    /// <summary>After the reopen is saved: the post goes to the eligible online partners again, as a new post does.</summary>
    public async Task AnnounceReopenedAsync(Guid requestId, CancellationToken ct)
    {
        try
        {
            var recipients = await feed.FindRecipientsAsync(requestId, ct);
            await notifier.NewPostAsync(recipients, ct);
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            logger.LogWarning(e, "Announcing reopened request {RequestId} failed", requestId);
        }
    }

    /// <summary>Line added to the customer's notification when the post reopened.</summary>
    public static string ReopenedNote(bool reopened) =>
        reopened ? " Bài đăng của bạn đã mở lại, hãy chọn báo giá khác hoặc chờ đối tác mới báo giá." : "";

    /// <summary>Vietnam time for messages ("trước 14:30").</summary>
    public static string LocalTime(DateTimeOffset at) => at.ToOffset(TimeSpan.FromHours(7)).ToString("HH:mm dd/MM", CultureInfo.InvariantCulture);

    private static void StampAssignment(OrderAssignment a, OrderStatus to, ActorType by, string? note, DateTimeOffset now)
    {
        a.Status = (byte)to;
        a.UpdatedAt = now;
        switch (to)
        {
            case OrderStatus.Accepted: a.AcceptedAt = now; break;
            case OrderStatus.OnTheWay: a.OnTheWayAt = now; break;
            case OrderStatus.Arrived: a.ArrivedAt = now; break;
            case OrderStatus.InProgress: a.StartedAt = now; break;
            case OrderStatus.CompletedByPartner: a.CompletedAt = now; break;
            case OrderStatus.Cancelled:
                a.CancelledAt = now;
                a.CancelledBy = (byte)by;
                a.CancelReason = note;
                break;
        }
    }

    private async Task StampOrderAsync(Order order, OrderStatus status, ActorType by, string? note, DateTimeOffset now, CancellationToken ct)
    {
        switch (status)
        {
            case OrderStatus.Accepted:
                order.AcceptedAt ??= now;
                break;
            case OrderStatus.InProgress:
                order.StartedAt ??= now;
                break;
            case OrderStatus.CompletedByPartner:
                order.CompletedByPartnerAt = now;
                order.AutoConfirmAt = now.AddHours(await configs.GetIntAsync("order.auto_confirm_hours", 24, ct));
                break;
            case OrderStatus.Cancelled:
                order.CancelledAt = now;
                order.CancelledBy = (byte)by;
                order.CancelReason = note;
                // Same as a cancelled post: nobody can keep chatting about a dead order.
                var conversations = await db.Conversations
                    .Where(c => c.OrderId == order.Id && c.Status == (byte)ConversationStatus.Active).ToListAsync(ct);
                foreach (var c in conversations)
                {
                    c.Status = (byte)ConversationStatus.ReadOnly;
                    c.UpdatedAt = now;
                }
                break;
        }
    }

    private static void AddHistory(Order order, OrderAssignment? assignment, OrderStatus from, OrderStatus to,
        ActorType by, Guid? userId, string? note, DateTimeOffset now) =>
        order.OrderStatusHistories.Add(new OrderStatusHistory
        {
            Id = Guid.CreateVersion7(),
            OrderAssignment = assignment,
            FromStatus = (byte)from,
            ToStatus = (byte)to,
            ChangedByType = (byte)by,
            ChangedByUserId = userId,
            Note = note,
            CreatedAt = now,
        });
}
