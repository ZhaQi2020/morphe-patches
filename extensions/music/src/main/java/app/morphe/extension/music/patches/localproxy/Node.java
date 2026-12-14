package app.morphe.extension.music.patches.localproxy;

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

    public String label() {
        return name.isEmpty() ? server : name;
    }

    public String toString() {
        return label() + "  " + server + ":" + port + (latency >= 0 ? "  " + latency + "ms" : "");
    }
}
