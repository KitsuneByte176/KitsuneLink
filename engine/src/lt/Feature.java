package lt;

/**
 * A pluggable piece of the engine. Discovery, file transfer and folder sharing are all Features.
 *
 * To add your own feature: implement this interface, then either
 *   - add it to the built-in list in Main.java, or
 *   - put it in a jar in ~/.lantransfer/features/ and list the class name in
 *     META-INF/services/lt.Feature (it is picked up automatically at startup).
 *
 * In start() a feature can plug into three places on the Engine:
 *   registerOp(...)    - a request other devices can send to this one over the secure channel
 *   registerRoute(...) - an HTTP endpoint the desktop window can call (127.0.0.1 only)
 *   registerState(...) - extra data included in GET /api/state
 */
public interface Feature {
    String id();

    default String description() { return ""; }

    void start(Engine engine) throws Exception;

    default void stop() {}
}
