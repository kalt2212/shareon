# Genera un PNG ficticio de 640x400 (cuadros de color). Uso: python3 png.py <salida.png>
import zlib,struct,sys
if len(sys.argv)!=2: sys.exit('Uso: python3 png.py <salida.png>')
w,h=640,400
def ch(t,d): return struct.pack('>I',len(d))+t+d+struct.pack('>I',zlib.crc32(t+d))
raw=b''.join(b'\0'+b''.join(bytes((30+x*180//w,90+y*120//h,160)) if (x//80+y//80)%2 else b'\xff\xff\xff' for x in range(w)) for y in range(h))
open(sys.argv[1],'wb').write(b'\x89PNG\r\n\x1a\n'+ch(b'IHDR',struct.pack('>IIBBBBB',w,h,8,2,0,0,0))+ch(b'IDAT',zlib.compress(raw,9))+ch(b'IEND',b''))
