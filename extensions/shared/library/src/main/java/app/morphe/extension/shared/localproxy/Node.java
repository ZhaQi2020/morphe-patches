package app.morphe.extension.shared.localproxy;

public class Node {
    public String name = "";
    public String server = "";
    public int port = 443;
    public String uuid = "";
    public boolean ws = true;
    public String path = "/";
    public String host = "";
    public String sni = "";
    public int latency = -1;
    /** 是否通过了经隧道发 HTTP 的真实探测。TCP 通不算。 */
    public boolean passed;

    public String label() {
        return name.isEmpty() ? server : name;
    }

    public String toString() {
        return label() + "  " + server + ":" + port + (latency >= 0 ? "  " + latency + "ms" : "");
    }
}
