# ADR-113: comprueba que ningún botón de la carpeta queda bajo la barra de navegación.
# Uso: python3 barras.py <pantalla.xml de uiautomator> <salida de "dumpsys window windows">
import re, sys
import xml.etree.ElementTree as ET

BOTONES = {
    'volver': r'Back|Atrás', 'buscar': r'Search|Buscar', 'ordenar': r'Sort|Ordenar',
    'más opciones': r'More options|Más opciones', 'añadir': r'Add|Añadir',
    'acciones del archivo': r'(Actions for|Acciones de) .+',
}
RECT = r'\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]'

def rect(texto):
    return tuple(int(n) for n in re.fullmatch(RECT, texto).groups())

def barra(ventanas):
    """Marco de la ventana NavigationBar0 y de la pantalla."""
    bloque = re.search(r'Window #\d+ Window\{[^}]*NavigationBar\d*\}:(.*?)(?=\n  Window #|\Z)', ventanas, re.S)
    if not bloque: sys.exit('No se encuentra la barra de navegación')
    marco = re.search(r'\bframe=(' + RECT + ')', bloque[1])
    pantalla = re.search(r'\bdisplay=(' + RECT + ')', bloque[1])
    if not marco or not pantalla: sys.exit('No se entiende el marco de la barra de navegación')
    return rect(marco[1]), rect(pantalla[1])

def botones(nodo, pulsable):
    """Texto y marco de cada nodo; si está dentro de algo que se pulsa, el marco entero de ese botón."""
    if nodo.get('clickable') == 'true': pulsable = nodo
    if nodo.get('content-desc'): yield nodo.get('content-desc'), rect((nodo if pulsable is None else pulsable).get('bounds'))
    for hijo in nodo: yield from botones(hijo, pulsable)

def main():
    if len(sys.argv) != 3: sys.exit('Uso: python3 barras.py <pantalla.xml> <ventanas.txt>')
    with open(sys.argv[2], encoding='utf-8', errors='replace') as f: nav, pantalla = barra(f.read())
    ancho, alto = pantalla[2] - pantalla[0], pantalla[3] - pantalla[1]
    # Sin la barra a un lado, la prueba no diría nada de ADR-113.
    if ancho <= alto: sys.exit(f'La pantalla no está en horizontal: {pantalla}')
    if not (0 < nav[2] - nav[0] < ancho / 2 and nav[3] - nav[1] == alto):
        sys.exit(f'La barra de navegación no está a un lado: {nav} en {pantalla}')
    print(f'pantalla {pantalla}, barra {nav}')
    nodos = list(botones(ET.parse(sys.argv[1]).getroot(), None))
    fallos = 0
    for nombre, patron in BOTONES.items():
        marcos = [r for texto, r in nodos if re.fullmatch(patron, texto)]
        if not marcos: print(f'FALTA {nombre}'); fallos += 1
        for r in marcos:
            vacio = r[0] >= r[2] or r[1] >= r[3]
            fuera = r[0] < pantalla[0] or r[1] < pantalla[1] or r[2] > pantalla[2] or r[3] > pantalla[3]
            tapado = r[0] < nav[2] and nav[0] < r[2] and r[1] < nav[3] and nav[1] < r[3]
            mal = vacio or fuera or tapado
            print(f'{"TAPADO" if mal else "libre"} {nombre} {r}'); fallos += mal
    sys.exit(1 if fallos else 0)

main()
