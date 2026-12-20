package net.oldschoolminecraft.hp.testing;

import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.protocol.Wire;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;

/** A Hydra client as Oxide behaves: connect, say HELLO. */
public class Client implements AutoCloseable
{
    public final Socket socket;
    public final DataInputStream in;

    public Client(int port, String token) throws IOException
    {
        socket = new Socket(InetAddress.getLoopbackAddress(), port);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(5000);
        in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        send(ClientMessages.hello(token));
    }

    public void send(byte[] frame) throws IOException
    {
        socket.getOutputStream().write(frame);
        socket.getOutputStream().flush();
    }

    /** The next frame the client is sent; null once the server closed its connection. */
    public Wire.Frame next() throws IOException
    {
        return Wire.readFrame(in, ChannelProtocol.MAX_FRAME);
    }

    /** How long {@link #next} waits before it throws a SocketTimeoutException. */
    public void setReadTimeout(int millis) throws IOException
    {
        socket.setSoTimeout(millis);
    }

    public void close()
    {
        try
        {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
