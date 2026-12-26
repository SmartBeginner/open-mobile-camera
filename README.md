<img src="marca/omc-512.png" width="112" alt="Ícone do OMC">

# OMC: Open Mobile Camera

Use o celular como webcam no Windows 10 e 11, por Wi-Fi ou cabo USB, com controle de câmera, zoom, foco, cor, filtros, fundo, resolução, quadros por segundo e bit-rate. Sem conta, sem anúncios, sem marca-d'água.

**[Baixar para Windows](https://github.com/SmartBeginner/open-mobile-camera/releases/latest/download/OMC-Setup.exe)** · **[Baixar para Android](https://github.com/SmartBeginner/open-mobile-camera/releases/latest/download/OMC.apk)** · [Página do produto](https://rcadegames.com.br/softwares/)

![Tela do OMC no PC](marca/tela.png)

*English: OMC turns an Android phone into a Windows webcam over Wi-Fi or USB. The interface is in Portuguese.*

## Como instalar

1. **No PC**, abra o `OMC-Setup.exe` e escolha:
   - **Completa:** aparece em todos os programas, inclusive no app Câmera. Instala um driver, que pede administrador e um reinício.
   - **Essencial:** sem driver. Atende Zoom, Meet, Discord, OBS e outros.
2. **No celular** (Android 8 ou mais novo), abra o `OMC.apk`. Ou ligue o cabo com a depuração USB ativa e, no OMC do PC, use a aba **PC** > **Instalar no celular**.
3. Conecte:
   - **Wi-Fi:** abra o OMC no celular, na mesma rede do PC, escolha-o na lista e clique em **Conectar**. Se não aparecer, digite o IP mostrado no celular.
   - **USB:** ligue o cabo e escolha o item "USB". O app abre sozinho.
4. Na primeira vez, toque em **Permitir** no celular.
5. No programa de vídeo, escolha a câmera **OMC** ou **OMC USB**. Se ele já estava aberto, reinicie-o.

O instalador ainda não tem assinatura digital paga. Se o Windows avisar que protegeu o computador, clique em **Mais informações** > **Executar assim mesmo**. Para conferir o arquivo, compare o SHA-256 com o publicado na [página da versão](https://github.com/SmartBeginner/open-mobile-camera/releases/latest).

Para remover: Configurações > Aplicativos > OMC. O driver aparece à parte, como USBip.

### OMC e OMC USB

São duas câmeras com a mesma imagem. A **OMC** não usa driver, mas não aparece em programas que só aceitam webcams com driver, como o app Câmera do Windows. Para eles existe a **OMC USB**, que o Windows trata como uma webcam USB comum. Quem escolheu a instalação essencial pode ativá-la depois, na aba **PC** > **Webcam em todos os apps**.

O driver é o [usbip-win2](https://github.com/vadimgrn/usbip-win2) 0.9.8.1 (BSD-2-Clause), assinado pela Microsoft. Antes de instalá-lo, salve seu trabalho: os aparelhos USB podem desconectar por instantes.

Para ativar a depuração USB: Configurações > Sobre o telefone > toque 7 vezes em "Número da versão"; depois, Opções do desenvolvedor > Depuração USB.

### PCs mais antigos

O OMC decodifica o vídeo na placa de vídeo quando ela aceita. Em processadores com até 4 threads, o **Modo leve** já vem ligado: pede 720p a 30 fps ao celular e simplifica a prévia. As duas opções ficam na aba **PC**, em **Desempenho**.

## Funções

| Área | Ajustes |
|---|---|
| Câmera | escolha da câmera e da lente, resolução até 4K, 10 a 60 fps, bit-rate de 0,5 a 60 Mbps, redução automática se a rede engasgar, H.264/H.265, paisagem/retrato, rotação, encaixe, espelhar |
| Lente | zoom, enquadramento automático no rosto, recorte e movimento, foco contínuo/travado/manual, lanterna, exposição, ISO, obturador, anticintilação, estabilização |
| Cor | balanço de branco, brilho, contraste, saturação, sombras, temperatura, matiz, nitidez, vinheta, granulação |
| Filtros | 27 filtros com intensidade |
| Rosto | suavizar pele, 10 acessórios, borrar rosto, olhos grandes, cabeção, rosto fino |
| Fundo | desfocar, cor ou imagem, com recorte por IA (no próprio celular) ou tela verde/azul |
| Texto | legenda, data e hora |
| Áudio | microfone do celular, redução de ruído, ganho |
| PC | pausar (F7), congelar (F8), foto (F9), gravar em MP4 (F10), perfis, reconexão automática |

Na prévia do PC, a roda do mouse dá zoom e arrastar move a imagem recortada. No celular, use a pinça. Só aparecem os ajustes que a câmera do seu celular suporta.

## Limites

- Programas que só usam a API nova de câmera do Windows (como o app Câmera) não enxergam a **OMC**, só a **OMC USB**.
- O driver da OMC USB roda no núcleo do Windows, e versões dele já tiveram relatos de tela azul. Se houver problema, remova-o.
- A OMC USB recomprime o vídeo em JPEG: usa mais processador que a OMC, principalmente acima de 1080p.
- A OMC USB oferece aos programas só até a resolução que o celular envia. Ao mudar a resolução no celular, ela se reconecta e o programa que a estiver usando pode precisar escolher a câmera de novo.
- Programas abertos como administrador só veem a OMC se ela for registrada com esse privilégio: em um terminal de administrador, rode `regsvr32` nas duas DLLs `omc-vcam`.
- O Windows não permite criar um microfone virtual sem driver. Para usar o som do celular em chamadas, instale um cabo de áudio virtual (como o VB-CABLE) e escolha-o na aba PC.
- H.265 exige as "Extensões de Vídeo HEVC" da Microsoft Store.
- O fps máximo depende da câmera do celular: muitos aparelhos (como o Redmi 22101316G, usado no teste) só liberam 30 fps para apps de terceiros.
- 4K a 60 fps pode passar do que o decodificador por software acompanha.
- O vídeo trafega sem criptografia na rede local. Só PCs autorizados no celular conectam, mas evite usar por Wi-Fi público; prefira o cabo.

## Código

- `android/`: app do celular (Java, Camera2, OpenGL ES, MediaCodec, ML Kit)
- `native/`: webcam virtual DirectShow, webcam USB (UVC por USB/IP) e decodificador (C++)
- `third_party/usbip-win2/`: instalador oficial do driver e sua licença
- `pc/`: programa do Windows (C#, WPF)
- `tools/`: celular simulado, teste de celular real, teste da webcam USB (`usbcam_test.py`) e verificador de shaders
- `instalador/`: instalador e desinstalador (C#, .NET Framework do Windows)
- `marca/`: ícone em SVG; `tools/icone.py` gera os demais formatos
- `build.ps1`: compila tudo e gera `saida/OMC-Setup.exe` e `saida/OMC.apk`

Para compilar: Windows 10/11, Android SDK, JDK 17, .NET SDK 10 e as ferramentas de C++ do Visual Studio.

## Licença

Código aberto para uso pessoal e uso comercial **com créditos**. **Revenda proibida.** Leia a [Licença OMC](LICENSE.md). Como restringe a venda, ela não é uma licença "open source" pela definição da OSI. Os componentes de terceiros estão em [TERCEIROS.md](TERCEIROS.md).
