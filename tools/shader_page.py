"""Gera uma página que compila todos os shaders do app em WebGL e desenha cada filtro."""
import json, re, sys, textwrap
src = open(sys.argv[1], encoding="utf8").read()
blocks = {m[1]: textwrap.dedent(m[2]) for m in re.finditer(r'String (\w+) = """\n(.*?)"""', src, re.S)}
names = re.findall(r'"([^"]+)"', re.search(r"FILTERS = \{(.*?)\};", src, re.S)[1])
blocks["CAMERA"] = blocks["CAMERA"].replace("#extension GL_OES_EGL_image_external : require\n", "").replace("samplerExternalOES", "sampler2D")
html = """<!doctype html><meta charset=utf8><title>shaders</title><style>body{background:#111;color:#eee;font:12px sans-serif;margin:4px}
div{display:inline-block;margin:2px}canvas{display:block}</style><pre id=log></pre><script>
const B=%s,N=%s,log=[];const W=300,H=168;
const c=document.createElement('canvas');c.width=W;c.height=H;const g=c.getContext('webgl',{preserveDrawingBuffer:true});
function sh(t,s,n){const x=g.createShader(t);g.shaderSource(x,s);g.compileShader(x);if(!g.getShaderParameter(x,g.COMPILE_STATUS))log.push(n+': '+g.getShaderInfoLog(x));return x}
function prog(f,n){const p=g.createProgram();g.attachShader(p,sh(g.VERTEX_SHADER,B.VERTEX,'V'));g.attachShader(p,sh(g.FRAGMENT_SHADER,f,n));g.bindAttribLocation(p,0,'aPos');g.linkProgram(p);if(!g.getProgramParameter(p,g.LINK_STATUS))log.push(n+' link');return p}
const im=document.createElement('canvas');im.width=640;im.height=360;const k=im.getContext('2d');
let gr=k.createLinearGradient(0,0,640,360);gr.addColorStop(0,'#3a6ea5');gr.addColorStop(1,'#c9b28a');k.fillStyle=gr;k.fillRect(0,0,640,360);
k.fillStyle='#2f7d3b';k.fillRect(0,260,640,100);k.fillStyle='#7a2230';k.fillRect(220,270,200,90);
k.fillStyle='#d9a184';k.beginPath();k.ellipse(320,180,70,95,0,0,7);k.fill();k.fillStyle='#2b1a12';k.beginPath();k.ellipse(320,105,75,40,0,0,7);k.fill();
for(const x of[295,345]){k.fillStyle='#fff';k.beginPath();k.ellipse(x,170,13,8,0,0,7);k.fill();k.fillStyle='#234';k.beginPath();k.arc(x,170,6,0,7);k.fill()}
k.strokeStyle='#923';k.lineWidth=5;k.beginPath();k.arc(320,205,28,.4,2.7);k.stroke();k.fillStyle='#fff';k.font='bold 34px sans-serif';k.fillText('ABC',30,60);
g.pixelStorei(g.UNPACK_FLIP_Y_WEBGL,true);const t=g.createTexture();g.bindTexture(g.TEXTURE_2D,t);g.texImage2D(g.TEXTURE_2D,0,g.RGBA,g.RGBA,g.UNSIGNED_BYTE,im);
for(const a of[[g.TEXTURE_MIN_FILTER,g.LINEAR],[g.TEXTURE_WRAP_S,g.CLAMP_TO_EDGE],[g.TEXTURE_WRAP_T,g.CLAMP_TO_EDGE]])g.texParameteri(g.TEXTURE_2D,...a);
const b=g.createBuffer();g.bindBuffer(g.ARRAY_BUFFER,b);g.bufferData(g.ARRAY_BUFFER,new Float32Array([0,0,1,0,0,1,1,1]),g.STATIC_DRAW);g.enableVertexAttribArray(0);g.vertexAttribPointer(0,2,g.FLOAT,false,0,0);
for(const n of['CAMERA','COPY','BLUR','BACKGROUND'])prog(B[n],n);
function show(label,F,fx,o){const p=prog('#define F '+F+'\\n'+B.EFFECT,label);g.useProgram(p);const u=n=>g.getUniformLocation(p,n);
g.uniform4f(u('uRect'),.5,.5,1,1);g.uniform1f(u('uAspect'),1);g.uniform2f(u('uPx'),1/1280,1/720);g.uniform1f(u('uTime'),3.3);g.uniform1f(u('uAmt'),1);
g.uniform4f(u('uAdj'),0,1,1,0);g.uniform4f(u('uAdj2'),0,0,0,o||0);g.uniform2f(u('uAdj3'),1,0);
g.uniform4fv(u('uFace'),[.5,.5,.27,0,0,0,0,0,0,0,0,0]);g.uniform4f(u('uEyes'),.461,.528,.539,.528);g.uniform1f(u('uFaces'),1);g.uniform1f(u('uFaceFx'),fx);
g.viewport(0,0,W,H);g.drawArrays(g.TRIANGLE_STRIP,0,4);const e=g.getError();if(e)log.push(label+' GL '+e);
const d=document.createElement('div'),q=document.createElement('canvas');q.width=W;q.height=H;q.getContext('2d').drawImage(c,0,0);d.append(label,q);document.body.append(d)}
N.forEach((n,i)=>show(i+' '+n,i,0));['Anônimo','Olhos grandes','Cabeção','Rosto fino'].forEach((n,i)=>show('Rosto: '+n,0,i+1));show('Pele 100%%',0,0,1);
document.getElementById('log').textContent=log.length?log.join('\\n'):'SHADERS OK: '+(N.length+4)+' programas';
</script>""" % (json.dumps(blocks), json.dumps(names))
open(sys.argv[2], "w", encoding="utf8").write(html)
