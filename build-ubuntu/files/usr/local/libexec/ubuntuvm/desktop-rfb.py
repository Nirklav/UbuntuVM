#!/usr/bin/python3

import asyncio
import os
import socket


async def copy_stream(reader, writer):
    while data := await reader.read(65536):
        writer.write(data)
        await writer.drain()
    writer.write_eof()


async def relay(client_reader, client_writer):
    try:
        peer = client_writer.get_extra_info("peername")
        # Slirp gives forwarded host Unix connections its reserved gateway address.
        if not peer or peer[0] != "10.0.2.2":
            return
        desktop_reader, desktop_writer = await asyncio.open_unix_connection("/run/ubuntuvm-display/rfb")
        try:
            async with asyncio.TaskGroup() as transfers:
                transfers.create_task(copy_stream(client_reader, desktop_writer))
                transfers.create_task(copy_stream(desktop_reader, client_writer))
        finally:
            desktop_writer.close()
    except* OSError:
        pass
    finally:
        client_writer.close()


async def main():
    if os.environ.get("LISTEN_PID") != str(os.getpid()) or os.environ.get("LISTEN_FDS") != "1":
        raise RuntimeError("Expected the desktop socket from systemd")
    async with await asyncio.start_server(relay, sock=socket.socket(fileno=3)) as server:
        await server.serve_forever()


if __name__ == "__main__":
    asyncio.run(main())
