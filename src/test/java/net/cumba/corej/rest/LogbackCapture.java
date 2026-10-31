package net.cumba.corej.rest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.slf4j.LoggerFactory;

/**
 * The Logback events one logger receives while the capture is open: it attaches a list appender to
 * the named logger and sets the logger's level; {@link #close()} detaches and stops the appender
 * and restores the level. One shared capture instead of an inline appender per test class.
 */
public final class LogbackCapture implements AutoCloseable
{

    private final Logger logger;

    private final Level previous;

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    /**
     * Starts capturing.
     *
     * @param aSource
     *            the class whose logger is captured
     * @param aLevel
     *            the level the logger is set to while the capture is open
     */
    public LogbackCapture(Class<?> aSource, Level aLevel)
    {
        logger = (Logger) LoggerFactory.getLogger(aSource);
        previous = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(aLevel);
    }


    /**
     * Returns every event captured so far, in order.
     *
     * @return the events
     */
    public List<ILoggingEvent> events()
    {
        return List.copyOf(appender.list);
    }


    /**
     * Returns the formatted messages of the events captured at exactly {@code aLevel}, in order.
     *
     * @param aLevel
     *            the level to select
     * @return the messages
     */
    public List<String> messagesAt(Level aLevel)
    {
        return events().stream().filter(e -> e.getLevel().equals(aLevel))
                .map(ILoggingEvent::getFormattedMessage).toList();
    }


    @Override
    public void close()
    {
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(previous);
    }
}
