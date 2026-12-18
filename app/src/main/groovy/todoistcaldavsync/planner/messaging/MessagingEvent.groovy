package todoistcaldavsync.planner.messaging

/** Normalized inbound event. Provider callbacks acknowledge only after successful queue admission. */
final class MessagingEvent {
    final String eventId
    final String type
    final String actorId
    final String channelId
    final String messageTs
    final String threadTs
    final String text
    final boolean bot
    /** Exact server-resolved interactive intent, retained for durable replay; never a bare text command. */
    final Map review

    MessagingEvent(Map values = [:]) {
        this.eventId = values.eventId?.toString()
        this.type = values.type?.toString()
        this.actorId = values.actorId?.toString()
        this.channelId = values.channelId?.toString()
        this.messageTs = values.messageTs?.toString()
        this.threadTs = values.threadTs?.toString()
        this.text = values.text?.toString() ?: ''
        this.bot = values.bot == true
        this.review = Collections.unmodifiableMap(new LinkedHashMap(values.review instanceof Map ? values.review as Map : [:]))
    }

    String rootThreadTs() { threadTs ?: messageTs }
    boolean isCommand() { type == 'command' || type == 'app_mention' }
}

final class PublishedMessage {
    final String channelId
    final String messageTs
    final String threadTs
    final String status
    final String error

    PublishedMessage(Map values = [:]) {
        this.channelId = values.channelId?.toString()
        this.messageTs = values.messageTs?.toString()
        this.threadTs = (values.threadTs ?: values.messageTs)?.toString()
        this.status = values.status?.toString() ?: 'DELIVERED'
        this.error = values.error?.toString()
    }

    boolean delivered() { status == 'DELIVERED' && channelId && messageTs }
}
