package com.colmeia.radiomapper.io;

/**
 * Teto de resolução das imagens de fundo.
 *
 * <p>Era aqui que a ortofoto inteira era decodificada numa textura só.
 * Hoje ela vem em blocos, sob demanda, pelo {@link FotoBlocos} — e a
 * resolução de cada bloco sai do zoom, não de um teto fixo. O
 * que sobrou desta classe é a escolha de qualidade, que ainda vale para
 * <b>arquivo sem pirâmide interna</b> (PNG, JPG, TIFF de uma
 * resolução só): esse precisa ser lido de uma vez, e aí o
 * teto continua sendo o que decide quanta memória ele ocupa.
 */
public final class ImageLoader {

    /**
     * Opções de qualidade oferecidas ao usuário.
     *
     * O número é o maior lado, em pixels, da imagem que fica na
     * memória. Cada degrau dobra o lado e portanto QUADRUPLICA a
     * memória: um voo de 25600x32768 ocupa ~200 MB a 4096 e ~800 MB a
     * 8192. Ortofoto com pirâmide interna não passa mais por aqui —
     * ela vem em blocos e não tem teto a respeitar.
     */
    public enum Qualidade {
        RASCUNHO("Rascunho (rápido)", 2048),
        MEDIA("Média", 4096),
        ALTA("Alta", 8192),
        MAXIMA("Máxima (pesado)", 16384);

        private final String rotulo;
        private final int lado;

        Qualidade(String rotulo, int lado) { this.rotulo = rotulo; this.lado = lado; }

        public int lado() { return lado; }

        @Override public String toString() { return rotulo; }
    }

    private ImageLoader() {}
}
