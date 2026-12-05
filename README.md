# Cat Mini Print

App Android (Kotlin, sem Android Studio) para imprimir nas mini impressoras
térmicas "Cat Printer" via Bluetooth Low Energy: modelos MXW01, GB01, GB02,
GB03, MX05, MX06 e MX10, entre outros da mesma família.

## Recursos

- Buscar impressoras por Bluetooth LE e conectar (a impressora aparece
  como MXW01, GB01 etc.).
- Imprimir **texto** (renderizado com a fonte do sistema, com acentos).
- Imprimir **foto/imagem** da galeria (conversão para 1 bit com dithering
  Floyd-Steinberg).
- Imprimir **QR Code** (gerado com ZXing).
- **Impressão em lote**: fila com textos, imagens e QR Codes, impressos
  em sequência com avanço de papel entre os itens.
- **Rotação** da impressão: 0°, 90°, 180° ou 270°.
- Seleção de modelo (o MX10 usa comandos de avanço de papel de 2 bytes;
  os demais usam 1 byte).

## Como funciona (protocolo)

As impressoras falam BLE no serviço `0xae30`, característica de dados
`0xae01`. Os pacotes seguem o formato `51 78 CMD 00 LEN_LO LEN_HI DATA
CRC8 FF`, com CRC-8 (poli 0x07) calculado somente sobre o campo DATA.
Cada linha de imagem tem 384 pixels (48 bytes), 1 bit por pixel, com os
bits de cada byte invertidos. O app envia o modo de imagem, as sequências
de "lattice", as linhas da imagem e o avanço de papel no final.

Referências do protocolo (engenharia reversa pública):
- Biblioteca Thermal_Printer, de bitbank2 (Larry Bank).
- Projeto Cat-Printer, de NaitLee.

## Compilação (GitHub Actions, sem Android Studio)

1. Envie todos os arquivos deste projeto para o repositório
   `mygitspacebr/CatMiniPrint01`, branch `main`.
2. Adicione o arquivo `.github/workflows/build-apk.yml` pelo site do
   GitHub (o Muse GitHub App não consegue criar arquivos de workflow
   pela API).
3. Cada push dispara a Action "Build APK". O APK fica em
   Actions > Artifacts > `app-debug-apk` (`app-debug.apk`).
4. Instale o APK no celular, ligue a impressora, abra o app, toque em
   "Buscar impressora", escolha a MXW01 e toque em "Conectar".

## Teste

O teste real precisa da impressora física por perto: o app não consegue
imprimir sem ela. Comece imprimindo um texto curto; se sair em branco
ou falhar, confira no registro do app as mensagens de conexão e tente
outro modelo no seletor (algumas variantes mudam pequenos detalhes
do protocolo).

### v1.1 — o que mudou

A v1.0 conectava, mas não imprimia nada na MXW01. A causa era a
sequência de impressão incompleta: faltavam os comandos de início de
sessão, DPI, velocidade, energia e atualização, e o comando 0xBE era
enviado com o valor errado. A v1.1 usa a sequência completa do projeto
Cat-Printer (estado -> iniciar -> DPI 200 -> velocidade -> energia ->
aplicar energia -> atualizar -> lattice), respeita o controle de fluxo
(pausa/retomada) da impressora, usa avanço de papel de 2 bytes e
adiciona:

- Botão "Testar avanço de papel": só avança o papel, sem imprimir.
  Se o papel avançar, a comunicação BLE funciona e o problema é só
  na impressão; se nem ele avançar, o problema é na conexão/envio.
- Opção "Impressora nova (prefixo 0x12)": modelos novos como a MXW01
  usam um prefixo 0x12 no comando de início de impressão. A opção já
  vem marcada para os modelos MX e desmarcada para GB/GT.
- Registro mais detalhado: cada falha de escrita e cada pausa da
  impressora aparece no registro do app.

## Licença

Código escrito do zero para este projeto. O protocolo usado é documentado
publicamente nas referências acima.
