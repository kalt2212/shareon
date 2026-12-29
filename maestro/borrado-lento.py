#!/usr/bin/env python3
"""borrado-lento.py <puerto> <puerto del WebDAV> <carpeta>: pasarela local que retiene el borrado de una carpeta.

Deja pasar todo tal cual, salvo el DELETE de <carpeta>: lo guarda hasta que alguien pide GET /seguir. Así el guion
"seleccion" puede pulsar "No borrar el resto" con el borrado en marcha, tarde lo que tarde el emulador.
"""
import socket
import sys
import threading

# Menos que los 60 s que la app espera una respuesta de WebDAV: si nadie pide /seguir, falla el guion, no la red.
ESPERA = 50


def copiar(origen, destino, antes=lambda datos: None):
    try:
        while True:
            datos = origen.recv(65536)
            if not datos:
                break
            antes(datos)
            destino.sendall(datos)
    except OSError:
        pass  # Un lado ha cortado, por ejemplo al cancelar una descarga.
    for extremo in (origen, destino):
        try:
            extremo.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


def atender(cliente, puerto_dav, borrado, seguir):
    with cliente:
        inicio = cliente.recv(65536)
        if inicio.startswith(b"GET /seguir "):
            seguir.set()
            cliente.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
            return
        with socket.create_connection(("127.0.0.1", puerto_dav)) as servidor:
            def retener(datos):
                # Cada petición empieza en su propio bloque: el cliente espera la respuesta antes de enviar otra.
                if datos.startswith(borrado):
                    seguir.wait(ESPERA)

            vuelta = threading.Thread(target=copiar, args=(servidor, cliente), daemon=True)
            vuelta.start()
            retener(inicio)
            servidor.sendall(inicio)
            copiar(cliente, servidor, retener)
            vuelta.join()


def main():
    puerto, puerto_dav, carpeta = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]
    seguir = threading.Event()
    with socket.create_server(("127.0.0.1", puerto)) as escucha:
        while True:
            cliente, _ = escucha.accept()
            threading.Thread(target=atender, args=(cliente, puerto_dav, f"DELETE /{carpeta}".encode(), seguir), daemon=True).start()


if __name__ == "__main__":
    main()
